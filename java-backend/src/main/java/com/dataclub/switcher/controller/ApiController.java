package com.dataclub.switcher.controller;

import com.dataclub.switcher.model.AiModelConfig;
import com.dataclub.switcher.service.ConfigService;
import com.dataclub.switcher.service.LlmCascadeClient;
import com.dataclub.switcher.service.RouterService;
import com.dataclub.switcher.service.SseService;
import com.dataclub.switcher.service.SwitcherModelService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.*;
import java.util.regex.Pattern;

/**
 * HTTP-API des Switchers — vollstaendiger Port der Node-server.js Endpoints.
 *
 * Endpoints:
 *   GET  /api/status            — voller State (provider, keys masked, chain, etc.)
 *   GET  /api/whoami            — plain-text Modell-Identitaet
 *   GET  /api/banner            — quota-warn-snippet fuer Wrapper (max 5min frisch)
 *   GET  /api/key/{provider}    — voller Key (nur localhost!)
 *   POST /api/switch            — Provider/Modell wechseln + ccr-Restart + Marker
 *   GET  /api/auto              — auto-mode + chain + position + thresholds
 *   POST /api/auto              — mode/chain/position/thresholds setzen
 *   POST /api/warn              — Wrapper meldet 90%-Warnung
 *   POST /api/quota-error       — Wrapper meldet 100%; auto→failover, manual→banner
 *   POST /api/chain-reset       — chain_position = 0
 *   POST /api/chain-promote     — zurueck auf Anthropic primary
 *   POST /api/recheck-now       — manueller auto-promote-Trigger
 *   POST /api/restart           — Wrapper-Restart-Marker schreiben
 *   GET  /api/events            — SSE-Stream fuer UI-Updates
 *   GET  /api/cascade-health    — llm-cascade-Reachability
 *   GET  /api/cascade-models    — Modell-Liste aus llm-cascade
 *   GET  /api/cascades          — Cascade-Bereiche (Proxy zu llm-cascade, fuer ki-cascades-view)
 */
@RestController
@RequestMapping("/api")
@CrossOrigin(origins = "*")
public class ApiController {

    @Autowired private ConfigService configs;
    @Autowired private RouterService router;
    @Autowired private SseService sse;
    @Autowired private LlmCascadeClient cascade;
    /** Lokaler Modell-Context (Phase K, 2026-05-14) — ersetzt HTTP-Proxy zur Cascade fuer CRUD. */
    @Autowired private SwitcherModelService modelSvc;

    private static final String HOST_ROUTER_URL = "http://localhost:3456";
    private static final long FRESH_BANNER_MS = 5L * 60_000L;
    public  static final long COOLDOWN_MS     = 30L * 60_000L;

    private static final Map<String, String> CASCADE_TO_SWITCHER = Map.of(
        "gemini",     "google",
        "anthropic",  "anthropic",
        "openrouter", "openrouter",
        "deepseek",   "deepseek"
    );

    private static final Map<String, Pattern> KEY_PATTERNS = Map.of(
        "anthropic",  Pattern.compile("^sk-ant-(api03|oat01)-"),
        "google",     Pattern.compile("^AIza[A-Za-z0-9_-]{30,}$"),
        "openrouter", Pattern.compile("^sk-or-[A-Za-z0-9_-]{15,}$"),
        // DeepSeek-Keys folgen dem OpenAI-artigen Format `sk-<32+ hex/alphanum>`;
        // negativ-lookahead schließt anthropic/openrouter-Präfixe aus, damit
        // Fremdformate nicht fälschlich als DeepSeek durchgehen.
        "deepseek",   Pattern.compile("^sk-(?!ant-|or-)[A-Za-z0-9]{20,}$")
    );

    private static final Map<String, String> PRETTY_NAMES = new HashMap<>() {{
        put("claude-opus-4-7", "Claude Opus 4.7");
        put("claude-sonnet-4-6", "Claude Sonnet 4.6");
        put("claude-sonnet-4-5-20250929", "Claude Sonnet 4.5");
        put("claude-haiku-4-5-20251001", "Claude Haiku 4.5");
        put("claude-3-5-sonnet-20241022", "Claude 3.5 Sonnet");
        put("gemini-2.5-pro", "Gemini 2.5 Pro");
        put("gemini-2.5-flash", "Gemini 2.5 Flash");
        put("gemini-2.5-flash-lite", "Gemini 2.5 Flash Lite");
        put("gemini-3-pro-preview", "Gemini 3 Pro (Preview)");
        put("gemini-3-flash-preview", "Gemini 3 Flash (Preview)");
        put("deepseek-chat", "DeepSeek Chat V3.1");
        put("deepseek-reasoner", "DeepSeek Reasoner");
    }};
    private static String pretty(String id) { return id == null ? "?" : PRETTY_NAMES.getOrDefault(id, id); }

    /**
     * Fragt die llm-cascade nach dem Modell, das fuer eine Kategorie (z.B.
     * {@code orchestrator-cloud}) TATSAECHLICH serviert wuerde: das erste nach
     * {@code orderIdx} sortierte Modell, das enabled, nicht auto-disabled und
     * mit Key (oder keyless) nutzbar ist. Null wenn Cascade nicht erreichbar
     * oder die Kategorie leer ist — dann faellt whoami auf den gespeicherten
     * Namen zurueck.
     */
    private String resolveCascadeModel(String category) {
        JsonNode models = cascade.getModels();
        if (models == null || !models.isArray()) return null;
        String best = null;
        int bestOrder = Integer.MAX_VALUE;
        for (JsonNode m : models) {
            if (!category.equals(m.path("category").asText(""))) continue;
            if (!m.path("enabled").asBoolean(false)) continue;
            if (m.path("autoDisabled").asBoolean(false)) continue;
            boolean usable = m.path("keyConfigured").asBoolean(false)
                          || m.path("keyless").asBoolean(false);
            if (!usable) continue;
            int order = m.path("orderIdx").asInt(Integer.MAX_VALUE);
            if (order < bestOrder) {
                bestOrder = order;
                best = m.path("modelId").asText(null);
            }
        }
        return best;
    }

    // ─── Status ──────────────────────────────────────────────────────────────

    @GetMapping("/status")
    public Map<String, Object> status() {
        ObjectNode cfg = configs.readConfig();
        ObjectNode sw  = cfg.has("_switcher") && cfg.get("_switcher").isObject()
            ? (ObjectNode) cfg.get("_switcher") : configs.mapper().createObjectNode();
        ObjectNode keys = sw.has("keys") && sw.get("keys").isObject()
            ? (ObjectNode) sw.get("keys") : configs.mapper().createObjectNode();
        ArrayNode chain = derivedFailoverChain(sw);
        int position = sw.path("chain_position").asInt(0);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", configs.deriveProvider(cfg));
        out.put("model", cfg.path("model").isTextual() ? cfg.get("model").asText() : null);
        out.put("activeRoute", sw.has("activeRoute") ? sw.get("activeRoute") : null);
        out.put("mode", sw.path("mode").asText("manual"));
        // 2-Achsen-Supermodell: Pool (cloud|free|local) + Supermodell-Schalter.
        out.put("pool", sw.path("pool").asText("cloud"));
        out.put("supermodel", sw.path("supermodel").asBoolean(false));
        out.put("localOrchestratorPending", sw.path("localOrchestratorPending").asBoolean(false));
        // Gesetzt, wenn die aktive Zelle leer lief und die Session deshalb NICHT
        // neu gepinnt wurde (siehe repinIfActiveCellAffected): das gemeldete Modell
        // steht dann nicht mehr in seiner Zelle. Ohne das Feld sieht die UI einen
        // sauberen Status, obwohl Zelle und Session auseinanderlaufen.
        out.put("sessionStale", sw.path("sessionStale").asBoolean(false));
        out.put("fallback_chain", chain);
        out.put("chain_position", position);
        out.put("chain_exhausted", position >= chain.size());
        out.put("fallback", chain.size() > 0 ? chain.get(0) : null);
        // resolveKey() konsultiert die DB (app_settings) für google/openrouter/
        // deepseek und fällt auf settings.json (_switcher.keys) für anthropic
        // zurück. So sieht das UI dieselben Keys, die auch der Router/die
        // Cascade tatsächlich nutzen — keine Divergenz zwischen "UI sagt Key
        // fehlt" und "Backend nutzt DB-Key".
        String aKey = router.resolveKey("anthropic");
        String gKey = router.resolveKey("google");
        String oKey = router.resolveKey("openrouter");
        String dKey = router.resolveKey("deepseek");
        out.put("anthropicKeyMasked",  mask(aKey));
        out.put("googleKeyMasked",     mask(gKey));
        out.put("openrouterKeyMasked", mask(oKey));
        out.put("deepseekKeyMasked",   mask(dKey));
        out.put("hasAnthropicKey",  !aKey.isBlank());
        out.put("hasGoogleKey",     !gKey.isBlank());
        out.put("hasOpenRouterKey", !oKey.isBlank());
        out.put("hasDeepSeekKey",   !dKey.isBlank());
        out.put("lastWarn", sw.has("lastWarn") && !sw.get("lastWarn").isNull() ? sw.get("lastWarn") : null);
        return out;
    }

    @GetMapping(value = "/whoami", produces = MediaType.TEXT_PLAIN_VALUE)
    public String whoami() {
        ObjectNode cfg = configs.readConfig();
        String provider = configs.deriveProvider(cfg);
        JsonNode ar = cfg.path("_switcher").path("activeRoute");

        // ── Fix A (ehrliche Anzeige) ──────────────────────────────────────────
        // Laeuft der Haupt-Loop ueber die Kaskade (activeRoute.provider ==
        // llm-cascade), sagt der gespeicherte Name NICHT, was real serviert wird —
        // die Cascade waehlt das Top-Modell der Kategorie selbst. Wir fragen sie.
        if (ar.isObject() && "llm-cascade".equals(ar.path("provider").asText(""))) {
            String pool = cfg.path("_switcher").path("pool").asText("cloud");
            boolean sm = cfg.path("_switcher").path("supermodel").asBoolean(false);
            String category = sm ? "orchestrator-" + pool : pool;
            String real = resolveCascadeModel(category);
            if (real != null) {
                return pretty(real) + " via llm-cascade (" + category
                     + ") — real serviertes Modell";
            }
        }

        if (ar.isObject() && ("google".equals(provider) || "openrouter".equals(provider))) {
            String model = ar.path("model").asText("?");
            if ("google".equals(provider)) {
                return pretty(model) + " via Google AI Studio (Router) — entwickelt von Google";
            }
            String[] parts = model.split("/");
            String vendor = parts.length > 0 ? parts[0] : "unknown";
            String builder = switch (vendor) {
                case "anthropic"  -> "Anthropic";
                case "google"     -> "Google";
                case "meta-llama" -> "Meta";
                case "openai"     -> "OpenAI";
                case "deepseek"   -> "DeepSeek";
                default -> vendor;
            };
            return model + " via OpenRouter — entwickelt von " + builder;
        }
        if ("ollama".equals(provider)) {
            String model = ar.path("model").asText("?");
            return model + " via Ollama (lokal) — läuft lokal, nichts verlässt das interne Netz";
        }
        String m = cfg.path("model").asText("claude-sonnet-4-5-20250929");
        return pretty(m) + " (Anthropic direkt) — entwickelt von Anthropic";
    }

    @GetMapping(value = "/banner", produces = MediaType.TEXT_PLAIN_VALUE)
    public synchronized String banner() {
        ObjectNode cfg = configs.readConfig();
        ObjectNode sw = cfg.has("_switcher") && cfg.get("_switcher").isObject()
            ? (ObjectNode) cfg.get("_switcher") : null;
        if (sw == null) return "";
        JsonNode lastWarn = sw.path("lastWarn");
        if (!lastWarn.isObject()) return "";
        long at = lastWarn.path("at").asLong(0);
        if (at == 0 || System.currentTimeMillis() - at > FRESH_BANNER_MS) return "";

        int pos = sw.path("chain_position").asInt(0);
        ArrayNode chain = derivedFailoverChain(sw);
        String nextName = pos < chain.size() ? pretty(chain.get(pos).path("model").asText()) : "kein Fallback konfiguriert";
        int pct = lastWarn.path("percent").asInt(0);

        String line;
        if (pct >= 100) {
            line = "[SWITCHER-EVENT] Anthropic-Quota voll (100%). Im UI auf " + nextName
                 + " wechseln oder im Chat sagen \"wechsel auf gemini pro\". "
                 + "Sage dem User: \"⚠ Anthropic-Quota erreicht — switch auf " + nextName
                 + " empfohlen. Sag 'wechsel auf gemini pro' damit ich umstelle.\"";
        } else {
            line = "[SWITCHER-EVENT] Anthropic-Quota bei " + pct + "%. Manueller Modus: User entscheidet. "
                 + "Sage dem User: \"⚠ Anthropic-Quota bei " + pct + "% — bei 100% empfehle ich Wechsel auf "
                 + nextName + ". Sag dann 'wechsel auf gemini pro'.\"";
        }

        // Einmal-Snippet: nach dem Lesen wegwerfen
        sw.putNull("lastWarn");
        configs.writeConfig(cfg);
        return line;
    }

    @GetMapping("/key/{provider}")
    public ResponseEntity<?> getKey(@PathVariable String provider) {
        if (!Set.of("anthropic", "google", "openrouter", "deepseek").contains(provider)) {
            return ResponseEntity.badRequest().body(Map.of("error", "unknown provider"));
        }
        // resolveKey: google/openrouter aus der DB (app_settings), anthropic aus
        // settings.json — derselbe Key, den auch der Router nutzt (konsistente Anzeige).
        String k = router.resolveKey(provider);
        return ResponseEntity.ok(Map.of("provider", provider, "key", k));
    }

    // ─── Switch ──────────────────────────────────────────────────────────────

    public static class SwitchRequest {
        public String provider;
        public String model;
        // Nur anthropic (OAuth/Long-Token → settings.json/Wrapper). google/openrouter
        // pflegt ki-models-ui in der DB (app_settings) — nicht mehr über den Switch.
        public String anthropicKey;
    }

    @PostMapping("/switch")
    public synchronized ResponseEntity<?> doSwitch(@RequestBody SwitchRequest req) {
        if (req == null || req.provider == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "provider required"));
        }
        ObjectNode cfg = configs.readConfig();
        ObjectNode env = cfg.has("env") && cfg.get("env").isObject() ? (ObjectNode) cfg.get("env") : configs.mapper().createObjectNode();
        ObjectNode sw = cfg.has("_switcher") && cfg.get("_switcher").isObject() ? (ObjectNode) cfg.get("_switcher") : configs.mapper().createObjectNode();
        ObjectNode keys = sw.has("keys") && sw.get("keys").isObject() ? (ObjectNode) sw.get("keys") : configs.mapper().createObjectNode();

        // Aktives Modell VOR der Mutation festhalten — sw/cfg werden unten in-place
        // geändert, danach ist der alte Wert weg. Wird nach erfolgreichem Switch
        // als model_switch-Event geloggt (Timeline).
        String oldModelStr = describeActiveModel(sw, cfg);

        // Nur anthropic (OAuth/Long-Token) wird hier noch in settings.json gepflegt.
        // google/openrouter leben in der DB (app_settings) — ki-models-ui pflegt sie,
        // der Router liest sie via resolveKey(). Kein settings.json-Schreiben mehr
        // für sie = keine Divergenz (war die Ursache des „API key not valid"-Bugs).
        String aKey = req.anthropicKey;
        if (aKey != null && !aKey.isEmpty() && !"__UNCHANGED__".equals(aKey)) {
            if (!KEY_PATTERNS.get("anthropic").matcher(aKey).find()) {
                return ResponseEntity.badRequest().body(Map.of(
                    "error", "anthropic-Key hat falsches Format. Erwartet: " + KEY_PATTERNS.get("anthropic").pattern()));
            }
            keys.put("anthropic", aKey);
            // Teil C: echten API-Key (api03) auch in die geteilte DB (app_settings),
            // damit die llm-cascade Anthropic ueber den Router bedienen kann.
            if (aKey.startsWith("sk-ant-api03-")) modelSvc.setSetting("anthropicApiKey", aKey);
        }

        boolean routerNeedsRestart = false;
        if ("anthropic".equals(req.provider)) {
            // Teil C: Liegt ein echter Anthropic-API-Key in der DB (den die Cascade lesen
            // kann), laeuft Anthropic wie jeder Key UEBER den Router/Cascade. Nur ohne
            // solchen Key (= OAuth/Abo) bleibt es direkt -- die einzige Direkt-Ausnahme.
            String dbAnthropicKey = modelSvc.getSettingRaw("anthropicApiKey");
            boolean cascadeCanUseAnthropic = dbAnthropicKey != null
                && dbAnthropicKey.startsWith("sk-ant-api03-");
            if (cascadeCanUseAnthropic) {
                env.put("ANTHROPIC_API_KEY", "sk-ccr-anything");
                env.put("ANTHROPIC_BASE_URL", HOST_ROUTER_URL);
                cfg.put("model", "claude-sonnet-4-5-20250929"); // ccr-Platzhalter, Route entscheidet
                ObjectNode ar = configs.mapper().createObjectNode();
                ar.put("provider", "llm-cascade"); ar.put("model", "cloud");
                sw.set("activeRoute", ar);
                routerNeedsRestart = true;
            } else {
                env.remove("ANTHROPIC_API_KEY");
                env.remove("ANTHROPIC_BASE_URL");
                if (req.model != null) cfg.put("model", req.model); else cfg.remove("model");
                sw.remove("activeRoute");
            }
        } else if ("google".equals(req.provider)) {
            if (router.resolveKey("google").isBlank())
                return ResponseEntity.badRequest().body(Map.of("error", "Google AI Studio API Key fehlt"));
            Set<String> valid = Set.of("gemini-2.5-pro", "gemini-2.5-flash", "gemini-2.5-flash-lite",
                                        "gemini-3-pro-preview", "gemini-3-flash-preview");
            String safe = valid.contains(req.model) ? req.model : "gemini-2.5-pro";
            env.put("ANTHROPIC_API_KEY", "sk-ccr-anything");
            env.put("ANTHROPIC_BASE_URL", HOST_ROUTER_URL);
            cfg.put("model", "claude-sonnet-4-5-20250929");
            ObjectNode ar = configs.mapper().createObjectNode();
            ar.put("provider", "google"); ar.put("model", safe);
            sw.set("activeRoute", ar);
            routerNeedsRestart = true;
        } else if ("openrouter".equals(req.provider)) {
            if (router.resolveKey("openrouter").isBlank())
                return ResponseEntity.badRequest().body(Map.of("error", "OpenRouter API Key fehlt"));
            String safe = (req.model != null && req.model.contains("/")) ? req.model : "anthropic/claude-sonnet-4.5";
            env.put("ANTHROPIC_API_KEY", "sk-ccr-anything");
            env.put("ANTHROPIC_BASE_URL", HOST_ROUTER_URL);
            cfg.put("model", "claude-sonnet-4-5-20250929");
            ObjectNode ar = configs.mapper().createObjectNode();
            ar.put("provider", "openrouter"); ar.put("model", safe);
            sw.set("activeRoute", ar);
            routerNeedsRestart = true;
        } else {
            return ResponseEntity.badRequest().body(Map.of("error", "unknown provider: " + req.provider));
        }

        sw.put("provider", req.provider);
        sw.set("keys", keys);
        cfg.set("env", env);
        cfg.set("_switcher", sw);
        configs.writeConfig(cfg);
        router.writeRouterConfig();

        boolean routerOk = !routerNeedsRestart || router.restartRouter();

        ObjectNode marker = configs.mapper().createObjectNode();
        marker.put("provider", req.provider);
        if (cfg.has("model")) marker.set("model", cfg.get("model"));
        configs.writeRestartMarker("manual-switch", marker);

        // Map.of() lehnt null-Werte ab → bei Switch zu Anthropic ist activeRoute
        // bewusst null (siehe `sw.remove("activeRoute")` oben). HashMap erlaubt
        // nulls und löst das Problem.
        Map<String, Object> switchEvent = new HashMap<>();
        switchEvent.put("provider", req.provider);
        switchEvent.put("model", cfg.has("model") ? cfg.get("model").asText() : null);
        switchEvent.put("activeRoute", sw.has("activeRoute") ? sw.get("activeRoute") : null);
        sse.broadcast("switch", switchEvent);

        // Manuellen Modell-Switch in der Cascade-Timeline loggen (fire-and-forget).
        // Pool-/Supermodell-Switches werden bereits geloggt; der reine Modell-Switch
        // fehlte bisher → in der Mode-Events-Ansicht unsichtbar.
        String newModelStr = describeActiveModel(sw, cfg);
        cascade.logEvent("model_switch", oldModelStr, newModelStr, "user_switch");

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", routerOk);
        out.put("provider", req.provider);
        out.put("model", cfg.has("model") ? cfg.get("model").asText() : null);
        out.put("router", Map.of("ok", routerOk, "restarted", routerNeedsRestart));
        out.put("wrapperNotified", true);
        return ResponseEntity.ok(out);
    }

    /**
     * Beschreibt das aktive Modell als {@code provider:model}-String — für die
     * Timeline. Bei aktiver Route (google/openrouter) wird diese verwendet, sonst
     * das settings.json-Modell (anthropic-direkt).
     */
    private static String describeActiveModel(ObjectNode sw, ObjectNode cfg) {
        if (sw.has("activeRoute") && sw.get("activeRoute").isObject()) {
            JsonNode ar = sw.get("activeRoute");
            String p = ar.path("provider").asText("");
            String m = ar.path("model").asText("");
            if (!p.isEmpty() && !m.isEmpty()) return p + ":" + m;
            if (!m.isEmpty()) return m;
            if (!p.isEmpty()) return p;
        }
        String m = cfg.path("model").asText("");
        return m.isEmpty() ? "anthropic" : "anthropic:" + m;
    }

    // ─── Auto-Mode-Config ────────────────────────────────────────────────────

    @GetMapping("/auto")
    public Map<String, Object> getAuto() {
        ObjectNode sw = configs.getSwitcher();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mode", sw.path("mode").asText("manual"));
        out.put("fallback_chain", derivedFailoverChain(sw));
        out.put("chain_position", sw.path("chain_position").asInt(0));
        out.put("thresholds", sw.has("thresholds") ? sw.get("thresholds")
            : configs.mapper().createObjectNode().put("warn_percent", 90));
        return out;
    }

    public static class AutoRequest {
        public String mode;
        public List<Map<String, String>> fallback_chain;
        public Integer chain_position;
        public Map<String, Object> thresholds;
    }

    @PostMapping("/auto")
    public synchronized ResponseEntity<?> setAuto(@RequestBody AutoRequest req) {
        ObjectNode cfg = configs.readConfig();
        ObjectNode sw = cfg.has("_switcher") && cfg.get("_switcher").isObject()
            ? (ObjectNode) cfg.get("_switcher") : configs.mapper().createObjectNode();

        String oldMode = sw.path("mode").asText("manual");
        if (req.mode != null) {
            if (!Set.of("manual", "auto").contains(req.mode))
                return ResponseEntity.badRequest().body(Map.of("error", "mode must be manual or auto"));
            sw.put("mode", req.mode);
        }
        if (req.fallback_chain != null) {
            ArrayNode arr = configs.mapper().createArrayNode();
            for (Map<String, String> e : req.fallback_chain) {
                ObjectNode n = configs.mapper().createObjectNode();
                n.put("provider", e.get("provider"));
                n.put("model", e.get("model"));
                arr.add(n);
            }
            sw.set("fallback_chain", arr);
            sw.put("chain_position", 0);
        }
        if (req.chain_position != null) sw.put("chain_position", Math.max(0, req.chain_position));
        if (req.thresholds != null) sw.set("thresholds", configs.mapper().valueToTree(req.thresholds));

        cfg.set("_switcher", sw);
        configs.writeConfig(cfg);
        router.writeRouterConfig();
        String newMode = sw.path("mode").asText("manual");
        if (req.mode != null && !newMode.equals(oldMode))
            cascade.logEvent("auto".equals(newMode) ? "auto_on" : "auto_off", oldMode, newMode, "user_mode");
        sse.broadcast("auto-config", Map.of(
            "mode", newMode,
            "fallback_chain", derivedFailoverChain(sw)));
        return ResponseEntity.ok(Map.of("success", true));
    }

    // ─── Chain ───────────────────────────────────────────────────────────────

    @PostMapping("/chain-reset")
    public synchronized Map<String, Object> chainReset() {
        ObjectNode cfg = configs.readConfig();
        ObjectNode sw = cfg.has("_switcher") && cfg.get("_switcher").isObject()
            ? (ObjectNode) cfg.get("_switcher") : configs.mapper().createObjectNode();
        sw.put("chain_position", 0);
        cfg.set("_switcher", sw);
        configs.writeConfig(cfg);
        sse.broadcast("chain-reset", Map.of("chain_position", 0));
        return Map.of("success", true);
    }

    @PostMapping("/chain-promote")
    public synchronized Map<String, Object> chainPromote() {
        ObjectNode cfg = configs.readConfig();
        ObjectNode env = cfg.has("env") && cfg.get("env").isObject() ? (ObjectNode) cfg.get("env") : configs.mapper().createObjectNode();
        ObjectNode sw = cfg.has("_switcher") && cfg.get("_switcher").isObject() ? (ObjectNode) cfg.get("_switcher") : configs.mapper().createObjectNode();
        env.remove("ANTHROPIC_API_KEY");
        env.remove("ANTHROPIC_BASE_URL");
        cfg.remove("model");
        sw.put("provider", "anthropic");
        sw.put("chain_position", 0);
        sw.putNull("lastFailoverAt");
        sw.remove("activeRoute");
        cfg.set("env", env);
        cfg.set("_switcher", sw);
        configs.writeConfig(cfg);
        router.writeRouterConfig();
        configs.writeRestartMarker("chain-promote", null);
        sse.broadcast("chain-promoted", Map.of("to", "anthropic"));
        return Map.of("success", true);
    }

    // ─── Supermodell-Modus — 2 Achsen: Pool (cloud|free|local) × Supermodell ──
    // Pool wählt das Modellset + Privacy-Lane; Supermodell schaltet die
    // Opus-Orchestrierung (agentenlose curl-Delegation an die llm-cascade :8091)
    // darüber an/aus. KRITISCH: Pool=local ist FAIL-CLOSED — der Orchestrator
    // bleibt lokal, NIE wird automatisch auf Opus/Anthropic/Cloud gepinnt.

    private static final Set<String> POOLS = Set.of("cloud", "free", "local");

    @GetMapping("/supermodel")
    public Map<String, Object> getSupermodel() {
        ObjectNode sw = configs.getSwitcher();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", sw.path("supermodel").asBoolean(false));
        out.put("pool", sw.path("pool").asText("cloud"));
        out.put("localOrchestratorPending", sw.path("localOrchestratorPending").asBoolean(false));
        return out;
    }

    public static class SupermodelRequest { public Boolean enabled; }

    /**
     * Back-compat-Endpoint: nur die Supermodell-Achse umschalten, Pool unverändert.
     * Delegiert an {@link #setMode}. Antwortform der alten API bleibt
     * {@code {success, enabled, restart}}.
     */
    @PostMapping("/supermodel")
    public synchronized ResponseEntity<?> setSupermodel(@RequestBody SupermodelRequest req) {
        ModeRequest m = new ModeRequest();
        m.supermodel = req != null && Boolean.TRUE.equals(req.enabled);
        ResponseEntity<?> resp = setMode(m);
        if (resp.getStatusCode().is2xxSuccessful() && resp.getBody() instanceof Map<?, ?> body) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("success", body.get("success"));
            out.put("enabled", body.get("supermodel"));
            out.put("restart", body.get("restart"));
            return ResponseEntity.ok(out);
        }
        return resp;
    }

    public static class ModeRequest {
        public String pool;        // cloud | free | local
        public Boolean supermodel; // null = unverändert lassen
    }

    /**
     * Pool-bewusster 2-Achsen-Modus. Body {@code {pool?, supermodel?}} (beide
     * optional → partielle Updates). Persistiert {@code _switcher.pool} +
     * {@code _switcher.supermodel}.
     *
     * Orchestrator-Pinning (nur wenn supermodel=true):
     * <ul>
     *   <li><b>cloud/free</b> → Opus (Anthropic direkt) pinnen, Opus→Sonnet-Failover
     *       bleibt erhalten. Idempotent (kein Restart wenn schon Anthropic).</li>
     *   <li><b>local</b> → FAIL-CLOSED: NIE Opus/Anthropic/Cloud pinnen. Der
     *       Orchestrator muss lokal sein; solange kein lokales Modell aktiv ist,
     *       wird {@code localOrchestratorPending=true} gesetzt — aber niemals als
     *       „keep-alive" auf die Cloud ausgewichen. Lieber STOPP als Leak.</li>
     * </ul>
     */
    @PostMapping("/mode")
    public synchronized ResponseEntity<?> setMode(@RequestBody ModeRequest req) {
        ObjectNode cfg = configs.readConfig();
        ObjectNode sw = cfg.has("_switcher") && cfg.get("_switcher").isObject()
            ? (ObjectNode) cfg.get("_switcher") : configs.mapper().createObjectNode();

        // Alt-Werte für das Event-Logging (v0.19.0) festhalten, bevor sw überschrieben wird.
        String oldPool = sw.path("pool").asText("cloud");
        boolean oldSuper = sw.path("supermodel").asBoolean(false);

        // 1) Pool (validiert + persistiert; Default cloud)
        String pool = sw.path("pool").asText("cloud");
        if (req != null && req.pool != null && !req.pool.isBlank()) {
            if (!POOLS.contains(req.pool))
                return ResponseEntity.badRequest().body(Map.of("error", "pool must be cloud|free|local"));
            pool = req.pool;
        }
        sw.put("pool", pool);
        boolean poolChanged = !pool.equals(oldPool);

        // 2) Supermodell (null = unverändert)
        boolean superOn = req != null && req.supermodel != null
            ? req.supermodel : sw.path("supermodel").asBoolean(false);
        sw.put("supermodel", superOn);

        // 3) Orchestrator pool-bewusst pinnen
        boolean needRestart = false;
        if (superOn) {
            needRestart = pinOrchestratorForPool(cfg, sw, pool);
            if ("local".equals(pool)) {
                // local = fail-closed: KEIN client-seitiges Auto-Failover (Session-
                // Restart). Das serverseitige Failover (ollama→ollama, inkl.
                // Connection-Failover wenn ein Server wegbricht) macht die llm-cascade
                // im local-Pool. Keine (Cloud-)Kette scharf stellen.
                sw.put("mode", "manual");
                sw.remove("fallback_chain");
                sw.put("chain_position", 0);
            } else {
                // cloud/free: Auto-Failover-Kette scharf stellen. Deckt insbesondere
                // den anthropic-OAuth-Direktpfad ab (umgeht die Cascade → braucht die
                // client-seitige Kette als einziges Failover); via-Cascade-Pfade
                // failovern zusätzlich serverseitig.
                sw.put("mode", "auto");
                sw.set("fallback_chain", orchestratorFailoverChain(pool));
                sw.put("chain_position", 0);
            }
        } else {
            // Supermodell AUS (klassisch): das Top des gewählten Pools wird die aktive
            // Session. So läuft nach einem Pool-Wechsel IMMER ein Modell des Pools —
            // kein „Pool gewechselt, aber nichts davon aktiv"-Zustand. Für anthropic-
            // Top (OAuth) direkt, sonst via ccr→llm-cascade (free/local). Repin nur bei
            // echter Änderung (Pool gewechselt ODER gerade von Supermodell AN gekommen),
            // sonst kein ungefragter Restart der laufenden Session.
            if (poolChanged || oldSuper) {
                needRestart = pinPoolTop(cfg, sw, pool);
            }
            // Chain im AUS-Modus wird via derivedFailoverChain() aus der plain-Pool-
            // Kategorie der DB abgeleitet (kein hartkodierter Wert).
            sw.remove("fallback_chain");
            sw.put("chain_position", 0);
        }

        cfg.set("_switcher", sw);
        configs.writeConfig(cfg);
        router.writeRouterConfig();

        // v0.19.0 — Pool-/Supermodell-Umschaltungen in die Cascade-Events-Timeline
        // loggen (best-effort, blockiert den Switch nie). Nur bei echter Änderung.
        if (!pool.equals(oldPool)) {
            cascade.logEvent("pool_switch", oldPool, pool, "user_mode");
        }
        if (superOn != oldSuper) {
            cascade.logEvent(superOn ? "supermodel_on" : "supermodel_off", null, null, "user_mode");
        }

        // Läuft die Session über den ccr-Router (local→ollama oder cloud/free google/
        // openrouter-Top), muss ccr die neue Config laden. Anthropic-direkt = kein Router.
        if ("local".equals(pool) || (sw.has("activeRoute") && sw.get("activeRoute").isObject())) {
            router.restartRouter();
        }

        if (needRestart) {
            String reason = !superOn ? (poolChanged ? "pool-switch" : "supermodel-off")
                : "local".equals(pool) ? "supermodel-local" : "supermodel-on";
            configs.writeRestartMarker(reason, null);
        }

        boolean pending = sw.path("localOrchestratorPending").asBoolean(false);
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("pool", pool);
        ev.put("supermodel", superOn);
        ev.put("localOrchestratorPending", pending);
        sse.broadcast("mode", ev);
        // Back-compat: das Frontend hört noch auf 'supermodel'.
        sse.broadcast("supermodel", Map.of("enabled", superOn, "pool", pool));

        Map<String, Object> out = new LinkedHashMap<>(ev);
        out.put("success", true);
        out.put("restart", needRestart);
        if (superOn && "local".equals(pool) && pending) {
            out.put("note", "Lokaler Orchestrator gewählt, aber kein lokales Modell aktiv. "
                + "Fail-closed: kein Cloud-Ausweich. Ollama-Modell ziehen + aktivieren.");
        }
        return ResponseEntity.ok(out);
    }

    /**
     * Oberstes aktiviertes Modell der {@code orchestrator-{pool}}-Zelle (kleinster
     * orderIdx) = das Session-Modell (Konsistenz-Invariante). Anders als
     * {@link #orchestratorFailoverChain} wird hier NICHT auf Cloud-Provider gefiltert —
     * local/ollama ist als Session-Ziel legitim (Phase E). {@code null} = leere Zelle.
     */
    AiModelConfig orchestratorTopModel(String pool) {
        return topModelOfCategory("orchestrator-" + pool);
    }

    /**
     * Oberstes aktiviertes Modell der plain-{@code {pool}}-Kategorie (Supermodell AUS).
     * Das ist das Session-Modell im klassischen Modus. {@code null} = leere Zelle.
     */
    AiModelConfig poolTopModel(String pool) {
        return topModelOfCategory(pool);
    }

    /** Oberstes aktiviertes Modell (kleinster orderIdx) einer DB-Kategorie. */
    private AiModelConfig topModelOfCategory(String cat) {
        return modelSvc.listModels().stream()
            .filter(m -> cat.equals(m.getCategory()) && Boolean.TRUE.equals(m.getEnabled()))
            .min(java.util.Comparator.comparingInt(
                m -> m.getOrderIdx() == null ? Integer.MAX_VALUE : m.getOrderIdx()))
            .orElse(null);
    }

    /**
     * DATENGETRIEBENE Failover-Kette aus einer DB-Kategorie — editierbar wie jede
     * andere Rolle (Modelle hinzufügen/entfernen/umsortieren = orderIdx). Filtert
     * lokale Modelle bei cloud/free raus (Ollama ist kein Cloud-Failover-Ziel).
     * Leere Kategorie → leere Chain (fail-explicit: kein hartcodiertes Sicherheitsnetz).
     */
    private ArrayNode failoverChainForCategory(String cat, boolean isLocalPool) {
        java.util.List<AiModelConfig> ms = new java.util.ArrayList<>();
        for (AiModelConfig m : modelSvc.listModels()) {
            if (cat.equals(m.getCategory()) && Boolean.TRUE.equals(m.getEnabled())) ms.add(m);
        }
        ms.sort(java.util.Comparator.comparingInt(
            m -> m.getOrderIdx() == null ? Integer.MAX_VALUE : m.getOrderIdx()));
        ArrayNode chain = configs.mapper().createArrayNode();
        for (AiModelConfig m : ms) {
            String swProv = CASCADE_TO_SWITCHER.getOrDefault(m.getProvider(), m.getProvider());
            // local-Pool: ollama/lokal ERLAUBT (fail-closed = innerhalb local bleiben).
            // cloud/free: ollama wird uebersprungen — kein lokales Modell als Cloud-Fallback.
            if (!isLocalPool && !CASCADE_TO_SWITCHER.containsValue(swProv)) continue;
            ObjectNode e = configs.mapper().createObjectNode();
            e.put("provider", swProv);
            e.put("model", m.getModelId());
            chain.add(e);
        }
        return chain;
    }

    /**
     * Orchestrator-Failover (Supermodell AN): liest die {@code orchestrator-{pool}}-Zelle.
     * Leere Zelle → leere Chain (fail-explicit).
     */
    ArrayNode orchestratorFailoverChain(String pool) {
        return failoverChainForCategory("orchestrator-" + pool, "local".equals(pool));
    }

    /**
     * Pool-Default-Failover (Supermodell AUS): liest die plain-{@code {pool}}-Zelle
     * ({@code cloud} / {@code free} / {@code local}). Leere Zelle → leere Chain.
     */
    ArrayNode poolFailoverChain(String pool) {
        return failoverChainForCategory(pool, "local".equals(pool));
    }

    /**
     * Zentrale Ableitung der aktiven Failover-Chain aus dem Switcher-State:
     * <ol>
     * <li>Wenn {@code _switcher.fallback_chain} explizit gesetzt (mid-flight nach
     *     chain-promote / setMode), nutze diesen Wert.</li>
     * <li>Sonst: bei Supermodell=AN → {@code orchestrator-{pool}}, bei AUS → plain
     *     {@code {pool}}-Kategorie aus der DB.</li>
     * </ol>
     * Kein hartcodiertes Sicherheitsnetz mehr — leere DB-Kategorie ergibt leere
     * Chain, damit der User im UI sieht was tatsächlich konfiguriert ist.
     */
    ArrayNode derivedFailoverChain(ObjectNode sw) {
        if (sw.has("fallback_chain") && sw.get("fallback_chain").isArray()) {
            return (ArrayNode) sw.get("fallback_chain");
        }
        String pool = sw.path("pool").asText("cloud");
        boolean supermodel = sw.path("supermodel").asBoolean(false);
        return supermodel ? orchestratorFailoverChain(pool) : poolFailoverChain(pool);
    }

    private ObjectNode envOf(ObjectNode cfg) {
        return cfg.has("env") && cfg.get("env").isObject()
            ? (ObjectNode) cfg.get("env") : configs.mapper().createObjectNode();
    }

    /** Session direkt an Anthropic (kein Router), Modell = das Cascade-Top. */
    private void pinAnthropicDirect(ObjectNode cfg, ObjectNode sw, String model) {
        ObjectNode env = envOf(cfg);
        env.remove("ANTHROPIC_API_KEY");
        env.remove("ANTHROPIC_BASE_URL");
        cfg.set("env", env);
        if (model != null && !model.isBlank()) cfg.put("model", model); else cfg.remove("model");
        sw.put("provider", "anthropic");
        sw.remove("activeRoute");
    }

    /** Session über den ccr-Router (BASE_URL→:3456), Route = swProvider,model. */
    private void pinViaRouter(ObjectNode cfg, ObjectNode sw, String swProvider, String model) {
        ObjectNode env = envOf(cfg);
        env.put("ANTHROPIC_API_KEY", "sk-ccr-anything");
        env.put("ANTHROPIC_BASE_URL", HOST_ROUTER_URL);
        cfg.set("env", env);
        cfg.put("model", "claude-sonnet-4-5-20250929"); // ccr-Platzhalter, Route entscheidet
        ObjectNode ar = configs.mapper().createObjectNode();
        ar.put("provider", swProvider); ar.put("model", model);
        sw.set("activeRoute", ar);
        sw.put("provider", swProvider);
    }

    /**
     * Pool-bewusstes Orchestrator-Pinning. Alle Pools routen jetzt immer ueber
     * den ccr-Router → llm-cascade, der transparentes Failover + Pool x Area
     * Routing durchfuehrt. Kein provider-spezifisches Env-Handling mehr noetig.
     *
     * local = fail-closed: Ollama-only, kein Cloud-Ausweich.
     */
    private boolean pinOrchestratorForPool(ObjectNode cfg, ObjectNode sw, String pool) {
        // Supermodell AN: Session-Modell = Top der orchestrator-{pool}-Zelle,
        // Cascade-Routing-Target = orchestrator-{pool}.
        return pinTopForPool(cfg, sw, pool, orchestratorTopModel(pool), "orchestrator-" + pool);
    }

    /**
     * Supermodell AUS (klassisch): Session-Modell = Top der plain-{@code {pool}}-Zelle,
     * Cascade-Routing-Target = {@code {pool}}. Damit ist nach einem Pool-Wechsel IMMER
     * das Top des gewählten Pools aktiv (kein „nichts läuft"-Zustand).
     */
    private boolean pinPoolTop(ObjectNode cfg, ObjectNode sw, String pool) {
        return pinTopForPool(cfg, sw, pool, poolTopModel(pool), pool);
    }

    /**
     * Gemeinsame Pin-Logik für AN (orchestrator-{pool}) und AUS (plain {pool}).
     * @param top           das zu pinnende Top-Modell (oder null = leere Zelle)
     * @param cascadeTarget das ccr→llm-cascade Routing-Target (Kategorie-Name)
     *
     * Pfade: (1) anthropic-Top ohne anthropic-Key → anthropic-direkt (OAuth, Tools
     * erhalten). (2) local → fail-closed via ccr→ollama (kein Top = pending). (3)
     * cloud/free non-anthropic → ccr→llm-cascade auf den Kategorie-Target.
     */
    private boolean pinTopForPool(ObjectNode cfg, ObjectNode sw, String pool,
                                  AiModelConfig top, String cascadeTarget) {
        boolean hasAnthropicKey = !configs.getSwitcher()
            .path("keys").path("anthropic").asText("").isBlank();
        if (top != null
            && "anthropic".equalsIgnoreCase(top.getProvider())
            && !hasAnthropicKey) {
            pinAnthropicDirect(cfg, sw, top.getModelId());
            sw.remove("localOrchestratorPending");
            sw.put("chain_position", 0);
            return true;
        }

        // Route ueber den ccr-Router (→ llm-cascade → richtiger Provider).
        ObjectNode env = envOf(cfg);
        env.put("ANTHROPIC_API_KEY", "sk-ccr-anything");
        env.put("ANTHROPIC_BASE_URL", HOST_ROUTER_URL);
        cfg.set("env", env);
        cfg.put("model", "claude-sonnet-4-5-20250929"); // ccr-Platzhalter, Route entscheidet

        if ("local".equals(pool)) {
            // local = fail-closed: nur ollama, nie Cloud.
            if (top == null) {
                sw.put("localOrchestratorPending", true);
                sw.remove("activeRoute");
                sw.put("provider", "ollama");
                sw.put("chain_position", 0);
                return true;
            }
            sw.remove("localOrchestratorPending");
            ObjectNode ar = configs.mapper().createObjectNode();
            ar.put("provider", "ollama");
            ar.put("model", top.getModelId());
            sw.set("activeRoute", ar);
            sw.put("provider", "ollama");
            sw.put("chain_position", 0);
            return true;
        }

        // cloud/free: Route ueber llm-cascade auf die Kategorie (Target).
        sw.remove("localOrchestratorPending");
        ObjectNode ar = configs.mapper().createObjectNode();
        ar.put("provider", "llm-cascade");
        ar.put("model", cascadeTarget);
        if (top != null) ar.put("topModel", top.getModelId());
        sw.set("activeRoute", ar);
        sw.put("provider", "llm-cascade");
        sw.put("chain_position", 0);
        return true;
    }

    // ─── Repin nach Modell-Mutationen (Konsistenz Zelle ↔ Session) ───────────

    /**
     * Die Kategorie, aus der das Session-Modell gepinnt wird: Supermodell AN →
     * {@code orchestrator-{pool}}, AUS → plain {@code {pool}}. Gleiche Herleitung wie
     * in {@link #setMode}, damit Repin und Pool-Wechsel nie auseinanderlaufen.
     */
    private String activeSessionCategory(ObjectNode sw) {
        String pool = sw.path("pool").asText("cloud");
        return sw.path("supermodel").asBoolean(false) ? "orchestrator-" + pool : pool;
    }

    /** Zahl der aktivierten Modelle einer Kategorie. */
    private int enabledCountOfCategory(String cat) {
        int n = 0;
        for (AiModelConfig m : modelSvc.listModels()) {
            if (cat.equals(m.getCategory()) && Boolean.TRUE.equals(m.getEnabled())) n++;
        }
        return n;
    }

    /**
     * Schutzregel: eine {@code orchestrator-*}-Zelle darf NIE auf null aktive Modelle
     * fallen. Der Orchestrator IST das laufende Session-Modell — eine leere Zelle
     * bedeutet eine Session ohne Modell.
     *
     * @return Fehlermeldung, wenn die Mutation die letzte aktive Zeile der Zelle
     *         treffen würde, sonst {@code null} (= erlaubt).
     */
    private String blockIfLastOrchestrator(long id) {
        AiModelConfig m = modelSvc.findModelById(id).orElse(null);
        if (m == null || m.getCategory() == null) return null;
        String cat = m.getCategory();
        if (!cat.startsWith("orchestrator-")) return null;
        if (!Boolean.TRUE.equals(m.getEnabled())) return null;
        if (enabledCountOfCategory(cat) > 1) return null;
        return cat + " ist eine Orchestrator-Zelle und hätte danach kein aktives Modell mehr. "
             + "Der Orchestrator fährt die Session — erst ein Ersatzmodell aktivieren, "
             + "dann dieses abschalten.";
    }

    /**
     * Pinnt die Session neu, wenn eine Modell-Mutation die aktive Zelle verändert hat.
     * Ohne das bleiben {@code _switcher.activeRoute} und {@code model} auf dem alten Top
     * stehen, bis zufällig ein {@code POST /api/mode} kommt — die Session fährt dann ein
     * Modell, das in seiner Zelle nicht mehr obenauf (oder gar nicht mehr aktiv) ist.
     *
     * Der Restart-Marker wird NUR geschrieben, wenn sich das effektive Session-Ziel
     * wirklich ändert — ein Toggle in einer unbeteiligten Zeile soll keine laufende
     * Session neu starten.
     *
     * @param touched Kategorien, die die Mutation berührt hat
     * @return true, wenn neu gepinnt UND der Marker geschrieben wurde
     */
    private synchronized boolean repinIfActiveCellAffected(Collection<String> touched, String reason) {
        ObjectNode cfg = configs.readConfig();
        ObjectNode sw = cfg.has("_switcher") && cfg.get("_switcher").isObject()
            ? (ObjectNode) cfg.get("_switcher") : configs.mapper().createObjectNode();
        String active = activeSessionCategory(sw);
        if (touched == null || !touched.contains(active)) return false;

        // Rückfallebene: leere aktive Zelle NICHT ins Leere pinnen. Für Orchestrator-
        // Zellen verhindert das schon blockIfLastOrchestrator(); greift hier also nur
        // für plain-Pool-Zellen (Supermodell AUS).
        if (topModelOfCategory(active) == null) {
            sw.put("sessionStale", true);
            cfg.set("_switcher", sw);
            configs.writeConfig(cfg);
            sse.broadcast("session-stale", Map.of("category", active));
            return false;
        }

        String beforeModel = cfg.path("model").asText("");
        String beforeRoute = sw.path("activeRoute").toString();
        String beforeProvider = sw.path("provider").asText("");

        String pool = sw.path("pool").asText("cloud");
        boolean superOn = sw.path("supermodel").asBoolean(false);
        if (superOn) {
            pinOrchestratorForPool(cfg, sw, pool);
            if (!"local".equals(pool)) sw.set("fallback_chain", orchestratorFailoverChain(pool));
        } else {
            pinPoolTop(cfg, sw, pool);
            sw.remove("fallback_chain");
        }
        sw.put("chain_position", 0);
        sw.remove("sessionStale");
        cfg.set("_switcher", sw);
        configs.writeConfig(cfg);
        router.writeRouterConfig();

        boolean changed = !beforeModel.equals(cfg.path("model").asText(""))
            || !beforeRoute.equals(sw.path("activeRoute").toString())
            || !beforeProvider.equals(sw.path("provider").asText(""));

        if ("local".equals(pool) || sw.path("activeRoute").isObject()) router.restartRouter();

        if (changed) {
            configs.writeRestartMarker(reason, null);
            sse.broadcast("repin", Map.of("category", active, "reason", reason));
        }
        return changed;
    }

    /** Kategorien der Modelle zu den IDs — ohne {@code null}-Kategorien. */
    private Set<String> categoriesOf(Collection<Long> ids) {
        Set<String> out = new LinkedHashSet<>();
        if (ids == null) return out;
        for (Long id : ids) {
            if (id == null) continue;
            modelSvc.findModelById(id)
                .map(AiModelConfig::getCategory)
                .ifPresent(out::add);
        }
        return out;
    }

    // ─── Wrapper-Endpoints (warn / quota-error / recheck-now / restart) ──────

    public static class WarnRequest {
        public Integer percent;
        public String project;
        public String source;
    }

    @PostMapping("/warn")
    public synchronized Map<String, Object> warn(@RequestBody WarnRequest req) {
        ObjectNode cfg = configs.readConfig();
        ObjectNode sw = cfg.has("_switcher") && cfg.get("_switcher").isObject() ? (ObjectNode) cfg.get("_switcher") : configs.mapper().createObjectNode();
        ObjectNode lw = configs.mapper().createObjectNode();
        lw.put("percent", req.percent);
        lw.put("project", req.project);
        lw.put("source", req.source);
        lw.put("at", System.currentTimeMillis());
        sw.set("lastWarn", lw);
        cfg.set("_switcher", sw);
        configs.writeConfig(cfg);
        sse.broadcast("warn", lw);
        return Map.of("success", true);
    }

    public static class QuotaErrorRequest {
        public String project;
        public String sessionId;
    }

    @PostMapping("/quota-error")
    public synchronized Map<String, Object> quotaError(@RequestBody QuotaErrorRequest req) {
        ObjectNode cfg = configs.readConfig();
        ObjectNode sw = cfg.has("_switcher") && cfg.get("_switcher").isObject() ? (ObjectNode) cfg.get("_switcher") : configs.mapper().createObjectNode();

        // Map.of erlaubt keine null-Werte → HashMap + putIfNotNull
        Map<String, Object> ev = new HashMap<>();
        if (req != null && req.project   != null) ev.put("project",   req.project);
        if (req != null && req.sessionId != null) ev.put("sessionId", req.sessionId);
        ev.put("mode", sw.path("mode").asText("manual"));
        sse.broadcast("quota-error", ev);

        // Pool-Guard (fail-closed): in Local NIE automatisch wechseln — auch falls
        // mode irgendwie auf auto steht (defense-in-depth, kein Cloud-Leak).
        String pool = sw.path("pool").asText("cloud");
        if (!"auto".equals(sw.path("mode").asText("manual")) || "local".equals(pool)) {
            ObjectNode lw = configs.mapper().createObjectNode();
            lw.put("percent", 100);
            lw.put("project", req == null ? null : req.project);
            lw.put("source", "wrapper-quota-error");
            lw.put("at", System.currentTimeMillis());
            sw.set("lastWarn", lw);
            cfg.set("_switcher", sw);
            configs.writeConfig(cfg);
            return Map.of("action", "notify", "reason",
                "local".equals(pool) ? "local fail-closed (kein Cloud-Ausweich)" : "auto-mode disabled");
        }

        ArrayNode chain = derivedFailoverChain(sw);
        String currentProvider = configs.deriveProvider(cfg);
        int pos = sw.path("chain_position").asInt(0);

        if (!"anthropic".equals(currentProvider)) {
            String currentModel = cfg.path("model").asText("");
            for (int i = 0; i < chain.size(); i++) {
                if (currentProvider.equals(chain.get(i).path("provider").asText())
                        && currentModel.equals(chain.get(i).path("model").asText())) {
                    pos = i + 1; break;
                }
            }
        }

        ObjectNode keys = sw.has("keys") && sw.get("keys").isObject() ? (ObjectNode) sw.get("keys") : configs.mapper().createObjectNode();
        while (pos < chain.size()) {
            String tProv = chain.get(pos).path("provider").asText();
            // Anthropic ist immer reachable — Claude Code authentifiziert sich
            // beim Anthropic-direkt-Routing über sein eigenes OAuth/Login
            // (Max/Pro-Abo), KEIN Switcher-Key nötig.
            if ("anthropic".equals(tProv)) break;
            String keyName = "google".equals(tProv) ? "google" : "openrouter".equals(tProv) ? "openrouter" : null;
            if (keyName != null && !router.resolveKey(keyName).isBlank()) break;
            pos++;
        }

        if (pos >= chain.size()) {
            sw.put("chain_position", chain.size());
            sw.put("lastFailoverAt", System.currentTimeMillis());
            cfg.set("_switcher", sw);
            configs.writeConfig(cfg);
            sse.broadcast("chain-exhausted", Map.of("chain", chain));
            return Map.of("action", "exhausted", "reason", "alle Provider versagt oder kein Key");
        }

        ObjectNode target = (ObjectNode) chain.get(pos);
        String fromModel = cfg.path("model").asText(null);
        ObjectNode env = cfg.has("env") && cfg.get("env").isObject() ? (ObjectNode) cfg.get("env") : configs.mapper().createObjectNode();
        boolean targetIsAnthropic = "anthropic".equals(target.path("provider").asText());
        if (targetIsAnthropic) {
            // Anthropic-nativ (z.B. Opus→Sonnet): KEIN ccr → native Claude-Code-Subagents/
            // MCP bleiben, Supermodell läuft weiter (nur schwächerer Orchestrator).
            env.remove("ANTHROPIC_API_KEY");
            env.remove("ANTHROPIC_BASE_URL");
            cfg.put("model", target.path("model").asText("claude-sonnet-4-6"));
            sw.remove("activeRoute");
        } else {
            // Cloud (Gemini/OpenRouter) via ccr — degradiert (keine Subagents), aber läuft.
            env.put("ANTHROPIC_API_KEY", "sk-ccr-anything");
            env.put("ANTHROPIC_BASE_URL", HOST_ROUTER_URL);
            cfg.put("model", "claude-sonnet-4-5-20250929");
            sw.set("activeRoute", target.deepCopy());
        }
        sw.put("provider", target.path("provider").asText());
        sw.put("chain_position", pos + 1);
        sw.put("lastFailoverAt", System.currentTimeMillis());
        ObjectNode lastSwitch = configs.mapper().createObjectNode();
        lastSwitch.put("at", System.currentTimeMillis());
        ObjectNode from = configs.mapper().createObjectNode();
        from.put("provider", currentProvider);
        from.put("model", fromModel);
        lastSwitch.set("from", from);
        lastSwitch.set("to", target.deepCopy());
        lastSwitch.put("reason", "quota");
        sw.set("lastAutoSwitch", lastSwitch);
        cfg.set("env", env);
        cfg.set("_switcher", sw);
        configs.writeConfig(cfg);
        router.writeRouterConfig();
        if (!targetIsAnthropic) router.restartRouter(); // ccr-Restart nur für Cloud-Targets
        sse.broadcast("auto-switched", Map.of("to", target, "position", pos, "total", chain.size()));
        return Map.of("action", "switch", "target", target, "position", pos, "total", chain.size());
    }

    @PostMapping("/recheck-now")
    public Map<String, Object> recheckNow() {
        ObjectNode cfg = configs.readConfig();
        ObjectNode sw = cfg.has("_switcher") && cfg.get("_switcher").isObject() ? (ObjectNode) cfg.get("_switcher") : null;
        if (sw != null) {
            sw.put("lastFailoverAt", System.currentTimeMillis() - COOLDOWN_MS - 1000);
            cfg.set("_switcher", sw);
            configs.writeConfig(cfg);
        }
        // AutoPromoteService faengt das beim naechsten Tick — wir koennten hier auch direkt rufen.
        return Map.of("success", true);
    }

    @PostMapping("/restart")
    public Map<String, Object> restart() {
        configs.writeRestartMarker("manual-ui-restart", null);
        sse.broadcast("restart-requested", Map.of("source", "ui"));
        return Map.of("success", true);
    }

    // ─── SSE ─────────────────────────────────────────────────────────────────

    @GetMapping(value = "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events() { return sse.register(); }

    // ─── Cascade-Proxy ───────────────────────────────────────────────────────

    @GetMapping("/cascade-health")
    public Map<String, Object> cascadeHealth() {
        return Map.of("ok", cascade.isHealthy(), "url", cascade.url());
    }

    /**
     * Proxy zu llm-cascade GET /api/cascades.
     *
     * Liefert alle Cascade-Bereiche dynamisch (distinct category aus der DB).
     * Wird vom Frontend-Library-Component {@code <ki-cascades-view>} genutzt,
     * der per {@code KI_MODELS_API_BASE='/api'} auf diesen Endpoint zugreift.
     *
     * Fallback: liefert leeres Array wenn llm-cascade nicht erreichbar.
     */
    @GetMapping("/cascades")
    public com.fasterxml.jackson.databind.JsonNode cascades() {
        JsonNode all = cascade.getCascades();
        if (all == null || !all.isArray()) return all;
        // Supermodell-bewusste Sicht (2-Achsen-Modus):
        //   AUS → genau 1 Cascade = die Pool-Kategorie selbst (cloud|free|local) —
        //         das Modell, das Claude Code direkt faehrt (mit Failover).
        //   AN  → die Rollen-Compounds {rolle}-{pool} des aktiven Pools.
        // Anzeige über ALLE Pools (getrennt nach Modus) — der aktive Pool filtert
        // hier NICHT mehr; das Frontend soll die komplette Matrix sehen.
        ObjectNode sw = configs.getSwitcher();
        boolean supermodel = sw.path("supermodel").asBoolean(false);
        List<JsonNode> kept = new ArrayList<>();
        for (JsonNode c : all) {
            if (matchesModeAllPools(c.path("name").asText(""), supermodel)) kept.add(c);
        }
        // Supermodell AN: die Orchestrator-Zelle zuerst. <ki-cascades-view> ignoriert
        // den categoryOrder-Input und gruppiert selbst nach Pool — INNERHALB einer
        // Pool-Gruppe uebernimmt sie aber die Reihenfolge dieser Antwort. Also hier
        // sortieren, sonst steht der Chef irgendwo zwischen den anderen Rollen.
        if (supermodel) {
            kept.sort(Comparator.comparingInt(
                c -> c.path("name").asText("").startsWith("orchestrator-") ? 0 : 1));
        }
        ArrayNode out = configs.mapper().createArrayNode();
        kept.forEach(out::add);
        return out;
    }

    /** Supermodell-bewusste Pool-Filterung fuer die Cascade-Bereiche-View:
     *  AUS → genau die Pool-Kategorie selbst (cloud|free|local; free matcht auch
     *  die Legacy-Kategorie free-only). AN → nur die Rollen-Compounds {rolle}-{pool}. */
    static boolean matchesPoolMode(String cat, String pool, boolean supermodel) {
        if (cat == null || cat.isBlank()) return false;
        if (supermodel) {
            return cat.endsWith("-" + pool);
        }
        if ("free".equals(pool)) {
            return cat.equals("free") || cat.equals("free-only");
        }
        return cat.equals(pool);
    }

    /** Feste Kategorie-Taxonomie (aus der DB verifiziert). */
    private static final java.util.Set<String> CASCADE_POOLS =
        java.util.Set.of("cloud", "free", "local");
    private static final java.util.Set<String> CASCADE_AREAS =
        java.util.Set.of("general", "dev", "utility", "content");
    private static final java.util.Set<String> CASCADE_ROLES =
        java.util.Set.of("orchestrator", "implement", "review", "research", "dispatch");

    /**
     * Modus-bewusste Sicht über ALLE 3 Pools (reine Anzeige-Filterung für die
     * LIST-Endpoints /api/cascades + /api/categories). Der aktive Pool spielt
     * hier keine Rolle — das Frontend zeigt die komplette Matrix.
     *
     *   AUS (supermodel=false) → alle AREA-Kategorien aller Pools:
     *       bare {cloud,free,local} (inkl. Legacy free-only)
     *       + {general,dev,utility,content}-{cloud|free|local}
     *   AN  (supermodel=true)  → alle ROLLEN-Kategorien aller Pools:
     *       {orchestrator,implement,review,research,dispatch}-{cloud|free|local}
     *
     * Das Legacy bare "utility" (ohne Pool-Suffix) gehört in KEINE Matrix und
     * wird bewusst ausgeschlossen.
     */
    static boolean matchesModeAllPools(String cat, boolean supermodel) {
        if (cat == null || cat.isBlank()) return false;
        int dash = cat.lastIndexOf('-');
        String prefix = dash >= 0 ? cat.substring(0, dash) : null;
        String suffix = dash >= 0 ? cat.substring(dash + 1) : null;
        if (supermodel) {
            // Rollen-Compounds {rolle}-{pool}
            return prefix != null && suffix != null
                && CASCADE_ROLES.contains(prefix) && CASCADE_POOLS.contains(suffix);
        }
        // AUS: bare Pool-Namen (inkl. Legacy free-only) ...
        if (CASCADE_POOLS.contains(cat) || cat.equals("free-only")) return true;
        // ... plus AREA-Compounds {area}-{pool}. Legacy bare "utility" fällt hier
        // durch (kein Dash → prefix/suffix null) und wird korrekt ausgeschlossen.
        return prefix != null && suffix != null
            && CASCADE_AREAS.contains(prefix) && CASCADE_POOLS.contains(suffix);
    }

    /**
     * Proxy zu llm-cascade GET/PUT/DELETE /api/categories — Display-Metadaten
     * pro Kategorie (displayName, description, orderIdx). Wird vom Frontend
     * für den Inline-Edit in der Cascades-View + das Kategorie-Dropdown im
     * "Neues Modell hinzufügen"-Form genutzt.
     */
    @GetMapping("/categories")
    public com.fasterxml.jackson.databind.JsonNode categories() {
        // UNGEFILTERT (Metadaten-Endpoint): liefert ALLE Kategorien inkl. der bare
        // Areas (general/dev/utility/content), die die semantischen Routing-
        // Beschreibungen tragen. Die Cascades-View nutzt das als Lookup-Tabelle
        // (name → displayName/description) und LEITET die Beschreibung eines
        // Pool-Compounds {area}-{pool} aus der bare Area ab — genau der Text, der
        // das semantische Routing (Supermodell AUS) steuert. Würde man hier nach
        // Modus/Pool filtern, fehlten die bare-Area-Descriptions und die Karten
        // zeigten nur einen generischen Fallback. Die ANZEIGE-Filterung passiert
        // ohnehin client-seitig über visibleCategories + /api/cascades.
        return cascade.getCategories();
    }

    @PutMapping("/categories/{name}")
    public ResponseEntity<Map<String, Object>> categoryUpsert(@PathVariable String name,
                                                              @RequestBody com.fasterxml.jackson.databind.JsonNode body) {
        boolean ok = cascade.updateCategory(name, body);
        // Rename/Description-Edit live ans Frontend broadcasten → categoryTitles
        // (dynamisch aus /api/categories) + Bereich-Toggle aktualisieren sich.
        if (ok) sse.broadcast("category-updated", Map.of("name", name));
        return ok ? ResponseEntity.ok(Map.of("ok", true))
                  : ResponseEntity.status(502).body(Map.of("ok", false, "error", "llm-cascade upstream failed"));
    }

    @DeleteMapping("/categories/{name}")
    public ResponseEntity<Map<String, Object>> categoryDeleteMeta(@PathVariable String name) {
        boolean ok = cascade.deleteCategoryMeta(name);
        if (ok) sse.broadcast("category-updated", Map.of("name", name, "deleted", true));
        return ok ? ResponseEntity.ok(Map.of("ok", true))
                  : ResponseEntity.status(502).body(Map.of("ok", false, "error", "llm-cascade upstream failed"));
    }

    /**
     * Reset auf Werkseinstellungen: proxy zu llm-cascade
     * {@code POST /api/categories/reset-descriptions}. Setzt utility/content
     * (aktuell) auf die kanonischen Descriptions zurueck und broadcastet
     * pro geaenderter Kategorie ein SSE-Event, damit das Frontend die neuen
     * Texte sofort zeigt.
     */
    @PostMapping("/categories/reset-descriptions")
    public ResponseEntity<com.fasterxml.jackson.databind.JsonNode> categoryResetDescriptions() {
        com.fasterxml.jackson.databind.JsonNode result = cascade.resetCategoryDescriptions();
        if (result == null) {
            return ResponseEntity.status(502).build();
        }
        // Broadcast damit UI die neuen Texte sofort zeigt (ohne Reload).
        sse.broadcast("category-updated", Map.of("reset", true));
        return ResponseEntity.ok(result);
    }

    // ─── Provider-Server-Proxy (v0.8.0) ──────────────────────────────────────
    // Externe Inferenz-Server pro Modell. CRUD liegt in llm-cascade; hier nur
    // durchgereicht, damit <ki-provider-servers> (KI_MODELS_API_BASE='/api')
    // Server listen/anlegen/löschen kann. Das echte Routing greift erst mit
    // llm-cascade >= 0.8.0.

    @GetMapping("/provider-servers")
    public com.fasterxml.jackson.databind.JsonNode providerServers() {
        return cascade.getProviderServers();
    }

    @PutMapping("/provider-servers/{name}")
    public ResponseEntity<Map<String, Object>> providerServerUpsert(@PathVariable String name,
                                                                    @RequestBody com.fasterxml.jackson.databind.JsonNode body) {
        boolean ok = cascade.upsertProviderServer(name, body);
        return ok ? ResponseEntity.ok(Map.of("ok", true))
                  : ResponseEntity.status(502).body(Map.of("ok", false, "error", "llm-cascade upstream failed"));
    }

    @DeleteMapping("/provider-servers/{name}")
    public ResponseEntity<Map<String, Object>> providerServerDelete(@PathVariable String name) {
        boolean ok = cascade.deleteProviderServer(name);
        return ok ? ResponseEntity.ok(Map.of("ok", true))
                  : ResponseEntity.status(502).body(Map.of("ok", false, "error", "llm-cascade upstream failed"));
    }

    // ─── Cascade-Cooldown-Override (Tri-State, analog EduPro PR #37) ─────────

    @GetMapping("/cascade-cooldown-override")
    public Map<String, Object> getCooldownOverride() {
        ObjectNode sw = configs.getSwitcher();
        JsonNode v = sw.get("cascadeCooldownOverride");
        Map<String, Object> out = new LinkedHashMap<>();
        if (v == null || v.isNull()) {
            out.put("cooldownOverride", null);
            out.put("effective", "default");
            out.put("effectiveCooldown", true);
        } else if (v.asBoolean(true)) {
            out.put("cooldownOverride", Boolean.TRUE);
            out.put("effective", "explicit_on");
            out.put("effectiveCooldown", true);
        } else {
            out.put("cooldownOverride", Boolean.FALSE);
            out.put("effective", "explicit_off");
            out.put("effectiveCooldown", false);
        }
        return out;
    }

    public static class CooldownOverrideRequest { public Boolean cooldownOverride; }

    @PostMapping("/cascade-cooldown-override")
    public synchronized Map<String, Object> setCooldownOverride(@RequestBody CooldownOverrideRequest req) {
        ObjectNode cfg = configs.readConfig();
        ObjectNode sw = cfg.has("_switcher") && cfg.get("_switcher").isObject()
            ? (ObjectNode) cfg.get("_switcher") : configs.mapper().createObjectNode();
        if (req == null || req.cooldownOverride == null) {
            sw.putNull("cascadeCooldownOverride");
        } else {
            sw.put("cascadeCooldownOverride", req.cooldownOverride);
        }
        cfg.set("_switcher", sw);
        configs.writeConfig(cfg);
        sse.broadcast("cooldown-override", Map.of("value", req == null || req.cooldownOverride == null ? "default"
            : req.cooldownOverride ? "explicit_on" : "explicit_off"));
        return getCooldownOverride();
    }

    // ─── Cascade-Model enable/disable (proxy zu llm-cascade PUT /api/models/{id}) ──

    public static class ModelPatchRequest {
        public Boolean enabled;
        public Boolean autoDisabled;
        public Integer cooldown503OverrideSec;
    }

    @PostMapping("/cascade-models/{id}/toggle")
    public ResponseEntity<Map<String, Object>> toggleCascadeModel(@PathVariable long id,
                                                                  @RequestBody ModelPatchRequest req) {
        if (req == null || req.enabled == null)
            return ResponseEntity.badRequest().body(Map.of("ok", false, "error", "enabled required"));

        // Abschalten darf die Orchestrator-Zelle nicht leeren (HTTP 409, kein DB-Write).
        if (Boolean.FALSE.equals(req.enabled)) {
            String block = blockIfLastOrchestrator(id);
            if (block != null)
                return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("ok", false, "error", block));
        }

        String cat = modelSvc.findModelById(id).map(AiModelConfig::getCategory).orElse(null);
        boolean ok = modelSvc.patchModel(id, Map.of("enabled", req.enabled)).isPresent();
        sse.broadcast("model-toggled", Map.of("id", id, "enabled", req.enabled, "ok", ok));
        boolean repinned = ok && cat != null
            && repinIfActiveCellAffected(Set.of(cat), "model-toggle");
        return ResponseEntity.ok(Map.of("ok", ok, "id", id, "enabled", req.enabled, "repinned", repinned));
    }

    @PostMapping("/cascade-models/{id}/re-enable")
    public Map<String, Object> reEnableCascadeModel(@PathVariable long id) {
        String cat = modelSvc.findModelById(id).map(AiModelConfig::getCategory).orElse(null);
        boolean ok = modelSvc.patchModel(id,
            Map.of("autoDisabled", Boolean.FALSE, "enabled", Boolean.TRUE)).isPresent();
        sse.broadcast("model-reenabled", Map.of("id", id, "ok", ok));
        boolean repinned = ok && cat != null
            && repinIfActiveCellAffected(Set.of(cat), "model-re-enable");
        return Map.of("ok", ok, "id", id, "repinned", repinned);
    }

    // ─── Cascade-Models CRUD — lokale DB (Phase K) ───────────────────────────

    @PostMapping("/cascade-models")
    public ResponseEntity<Map<String, Object>> createCascadeModel(@RequestBody Map<String, Object> body) {
        try {
            AiModelConfig created = modelSvc.createModel(body);
            sse.broadcast("model-created", Map.of("ok", true, "id", created.getId()));
            return ResponseEntity.ok(Map.of(
                "ok", true,
                "id", created.getId(),
                "provider", created.getProvider(),
                "modelId", created.getModelId()
            ));
        } catch (IllegalArgumentException e) {
            // Service rejected (z.B. Duplikat oder Pflichtfeld fehlt) — HTTP 409,
            // damit das Frontend (prüft nur den HTTP-Status) den Fehler sieht.
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("ok", false, "error", e.getMessage()));
        }
    }

    @DeleteMapping("/cascade-models/{id}")
    public ResponseEntity<Map<String, Object>> deleteCascadeModel(@PathVariable long id) {
        // Löschen darf die Orchestrator-Zelle nicht leeren — gleiche Regel wie beim Toggle.
        String block = blockIfLastOrchestrator(id);
        if (block != null)
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("ok", false, "error", block));

        // Vor dem Delete: Modell-Details merken damit wir nachher entscheiden
        // können ob das gelöschte Modell der Live-aktive war.
        var deleted = modelSvc.findModelById(id);
        boolean ok = modelSvc.deleteModel(id);
        sse.broadcast("model-deleted", Map.of("id", id, "ok", ok));

        // Auto-Follow-up: war das das aktuell aktive Modell? Dann switche zum
        // ersten noch verfügbaren Modell (filter: hat Key + nicht autoDisabled).
        // Sonst bleibt cfg auf einem ins-Leere-Zeigen, was vermutlich zu einem
        // verwirrenden Banner/Status führt.
        if (ok && deleted.isPresent()) {
            autoSwitchIfActiveWasDeleted(deleted.get());
        }

        boolean repinned = ok && deleted.map(AiModelConfig::getCategory).isPresent()
            && repinIfActiveCellAffected(Set.of(deleted.get().getCategory()), "model-delete");
        return ResponseEntity.ok(Map.of("ok", ok, "id", id, "repinned", repinned));
    }

    /**
     * Prüft ob das gelöschte Modell der aktuell aktive Live-Provider war —
     * wenn ja, switche atomar zum ersten noch verfügbaren Modell. Wenn keins
     * mehr da ist, passiert nichts (Status wird stale, UI kann das anzeigen).
     */
    private void autoSwitchIfActiveWasDeleted(com.dataclub.switcher.model.AiModelConfig deleted) {
        ObjectNode cfg = configs.readConfig();
        ObjectNode sw = cfg.has("_switcher") && cfg.get("_switcher").isObject()
            ? (ObjectNode) cfg.get("_switcher") : configs.mapper().createObjectNode();
        String currentProvider = configs.deriveProvider(cfg);
        String currentModel = sw.path("activeRoute").path("model").asText(
            cfg.path("model").asText(""));

        String deletedSwProv = CASCADE_TO_SWITCHER.getOrDefault(deleted.getProvider(), deleted.getProvider());
        boolean wasActive = deletedSwProv.equals(currentProvider)
                         && (deleted.getModelId().equals(currentModel)
                             || (currentModel == null || currentModel.isEmpty()));
        if (!wasActive) return;

        // Erstes verfügbares Modell finden (Key gesetzt + nicht auto-disabled).
        com.dataclub.switcher.model.AiModelConfig replacement = null;
        for (com.dataclub.switcher.model.AiModelConfig m : modelSvc.listModels()) {
            if (Boolean.TRUE.equals(m.getAutoDisabled())) continue;
            if (!modelSvc.modelHasKey(m)) continue;
            replacement = m;
            break;
        }
        if (replacement == null) return;

        SwitchRequest req = new SwitchRequest();
        req.provider = CASCADE_TO_SWITCHER.getOrDefault(replacement.getProvider(), replacement.getProvider());
        req.model = replacement.getModelId();
        doSwitch(req); // schreibt config, Restart-Marker, broadcastet 'switch'-SSE
    }

    /**
     * Connectivity-Test bleibt Proxy zur llm-cascade — die hat die Provider-SDKs.
     * Die DB-IDs sind identisch (selbe Tabelle, beide Konsumenten lesen sie).
     */
    @PostMapping("/cascade-models/{id}/test")
    public JsonNode testCascadeModel(@PathVariable long id) {
        // Anthropic-Sonderfall: Test ruft direkt api.anthropic.com auf und braucht
        // einen echten sk-ant-Key. Max/Pro-OAuth (das für den Live-Switch reicht)
        // ist nicht für direkte API-Calls nutzbar. Kurzschluss mit klarer Message
        // statt die irreführende cascade-Fehlermeldung „Key nicht gesetzt".
        var maybeModel = modelSvc.findModelById(id);
        if (maybeModel.isPresent()) {
            var m = maybeModel.get();
            if ("anthropic".equalsIgnoreCase(m.getProvider()) && !modelSvc.modelHasRealKey(m)) {
                ObjectNode info = configs.mapper().createObjectNode();
                info.put("ok", false);
                info.put("skipped", true);
                info.put("error",
                    "Test braucht echten sk-ant-Key (api.anthropic.com-Call). "
                  + "Für reines Live-Switchen reicht der Max/Pro-Login von Claude Code — der ist nicht testbar. "
                  + "Wenn du den Test trotzdem willst: API-Key unter https://console.anthropic.com erstellen "
                  + "(separates Credits-Billing) und unten als anthropicApiKey eintragen.");
                sse.broadcast("model-tested", Map.of("id", id, "ok", false));
                return info;
            }
        }

        JsonNode r = cascade.testModel(id);
        sse.broadcast("model-tested", Map.of("id", id, "ok", r.path("ok").asBoolean(false)));
        return r;
    }

    public static class ReorderRequest { public java.util.List<Long> orderedIds; }

    @PostMapping("/cascade-models/reorder")
    public Map<String, Object> reorderCascadeModels(@RequestBody ReorderRequest req) {
        boolean ok = req != null && req.orderedIds != null && modelSvc.reorderModels(req.orderedIds);
        sse.broadcast("models-reordered", Map.of("ok", ok));
        // Umsortieren kann ein anderes Modell an die Spitze der aktiven Zelle heben —
        // dann ist das Session-Modell ein anderes als vorher.
        boolean repinned = ok
            && repinIfActiveCellAffected(categoriesOf(req.orderedIds), "model-reorder");
        return Map.of("ok", ok, "repinned", repinned);
    }

    // ─── Generic settingKey-basierte Keys — lokale DB (Phase K) ──────────────

    /** Listet alle Settings (Werte maskiert wo sensitive). */
    @GetMapping("/cascade-settings")
    public List<Map<String, Object>> cascadeSettings() {
        return modelSvc.listSettings();
    }

    public static class CascadeSettingRequest { public String value; }

    /** Setzt ein Setting. Leerer Wert = Override entfernen. */
    @PostMapping("/cascade-settings/{key}")
    public Map<String, Object> setCascadeSetting(@PathVariable String key,
                                                 @RequestBody CascadeSettingRequest req) {
        String v = req == null ? "" : (req.value == null ? "" : req.value);
        boolean ok = modelSvc.setSetting(key, v);
        sse.broadcast("setting-updated", Map.of("key", key, "ok", ok));
        return Map.of("ok", ok, "key", key);
    }

    // ─── Library-Settings-Vertrag (ki-models-ui ≥ 0.17.0) ───────────────────
    // Die Library trifft {base}/settings (GET) + {base}/settings/{key} (POST).
    // Dünne Aliase auf die bestehenden /cascade-settings-Methoden — gleiche
    // Daten (z. B. logPromptSnippet für <ki-privacy-settings>).

    @GetMapping("/settings")
    public List<Map<String, Object>> settings() {
        return cascadeSettings();
    }

    @PostMapping("/settings/{key}")
    public Map<String, Object> setSetting(@PathVariable String key,
                                          @RequestBody CascadeSettingRequest req) {
        return setCascadeSetting(key, req);
    }

    @GetMapping("/cascade-models")
    public Map<String, Object> cascadeModels() {
        List<AiModelConfig> models = modelSvc.listModels();
        Map<String, List<Map<String, Object>>> grouped = new LinkedHashMap<>();
        grouped.put("anthropic", new ArrayList<>());
        grouped.put("google", new ArrayList<>());
        grouped.put("openrouter", new ArrayList<>());
        for (AiModelConfig m : models) {
            String swProv = CASCADE_TO_SWITCHER.get(m.getProvider());
            if (swProv == null) continue;
            Map<String, Object> entry = new LinkedHashMap<>();
            // dbId fuer Toggle-Endpoints; modelId ist der LLM-Modell-Name
            entry.put("dbId", m.getId());
            entry.put("id", m.getModelId());
            entry.put("name", m.getDisplayName() != null ? m.getDisplayName() : m.getModelId());
            entry.put("free", false);
            entry.put("keyConfigured", modelSvc.modelHasKey(m));
            entry.put("enabled", Boolean.TRUE.equals(m.getEnabled()));
            entry.put("autoDisabled", Boolean.TRUE.equals(m.getAutoDisabled()));
            entry.put("autoDisabledReason", m.getAutoDisabledReason());
            grouped.get(swProv).add(entry);
        }
        return Map.of("source", "switcher-db", "url", cascade.url(), "grouped", grouped);
    }

    // ─── @dataclub/ki-models-ui Library-Endpoints (Phase L.4, 2026-05-14) ────
    // Die Library erwartet einen einheitlichen Vertrag (siehe README dort).
    // Die existierenden `/cascade-*`-Endpoints bleiben unverändert (Vanilla-
    // Frontend nutzt sie noch) — neu kommen `/ai-models`, `/api-keys`,
    // `/cascade-config` hinzu, die das Library-Format respektieren.

    /**
     * Flaches AiModel[]-Array (Library-Vertrag) — v0.8.1 Proxy zur Cascade
     * GET /api/models. Liefert ALLE Felder inkl. providerServerName,
     * providerBaseUrl, hardwareCompatible/-Reason, quality (gleiche geteilte DB).
     * Vorher baute der Switcher die Liste selbst und ließ die Server-/Hardware-
     * Felder weg → die Server-Spalte + das Hardware-Badge im UI hatten keine Daten.
     */
    @GetMapping("/ai-models")
    public com.fasterxml.jackson.databind.JsonNode listAiModels() {
        JsonNode all = cascade.getModels();
        if (all == null || !all.isArray()) return all;
        // Zustands-bewusst (2 Achsen), identisch zu /cascades + /categories:
        //   AUS → alle AREA-Kategorien aller Pools (bare {cloud,free,local} +
        //         {general,dev,utility,content}-{pool}).
        //   AN  → alle Rollen-Compounds {rolle}-{pool} aller Pools.
        // Über ALLE Pools (nicht nur der aktive), damit die Matrix-Tabelle im
        // Frontend die Modelle jeder Zelle sieht — nicht nur die des aktiven Pools.
        ObjectNode sw = configs.getSwitcher();
        boolean supermodel = sw.path("supermodel").asBoolean(false);
        ArrayNode out = configs.mapper().createArrayNode();
        for (JsonNode m : all) {
            if (matchesModeAllPools(m.path("category").asText(""), supermodel)) out.add(m);
        }
        return out;
    }

    @PostMapping("/ai-models")
    public ResponseEntity<Map<String, Object>> aiModelsCreate(@RequestBody Map<String, Object> body) {
        return createCascadeModel(body);
    }

    /**
     * v0.8.1 — Partielles Update (u.a. Server-Zuweisung `providerServerName` über
     * das Server-Dropdown). Proxy zur Cascade PUT /api/models/{id}, damit das Feld
     * persistiert UND der Auto-Provision-Trigger (Modell auf dem Server pullen)
     * greift. Der Switcher-eigene modelSvc kennt das Feld nicht.
     */
    @PutMapping("/ai-models/{id}")
    public ResponseEntity<Map<String, Object>> aiModelsUpdate(@PathVariable long id,
                                                              @RequestBody Map<String, Object> body) {
        // Ein PUT kann ein Modell deaktivieren ODER aus seiner Kategorie herausziehen —
        // beides kann die Orchestrator-Zelle leeren.
        boolean disabling = Boolean.FALSE.equals(body.get("enabled"));
        boolean movingOut = body.containsKey("category");
        if (disabling || movingOut) {
            String block = blockIfLastOrchestrator(id);
            if (block != null)
                return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("ok", false, "error", block));
        }

        Set<String> touched = new LinkedHashSet<>();
        modelSvc.findModelById(id).map(AiModelConfig::getCategory).ifPresent(touched::add);

        boolean ok = cascade.patchModel(id, body);
        sse.broadcast("model-updated", Map.of("id", id, "ok", ok));
        if (!ok) return ResponseEntity.ok(Map.of("ok", false, "error", "llm-cascade upstream failed"));

        // llm-cascade nimmt orderIdx ueber PUT nicht an — lokal nachziehen, sonst
        // meldet der Endpoint ok:true und die Position bleibt, wie sie war.
        if (body.get("orderIdx") instanceof Number oi) {
            modelSvc.patchModel(id, Map.of("orderIdx", oi.intValue()));
        }

        // Nach dem Patch erneut lesen — die Kategorie kann sich gerade geändert haben.
        modelSvc.findModelById(id).map(AiModelConfig::getCategory).ifPresent(touched::add);
        boolean repinned = repinIfActiveCellAffected(touched, "model-update");
        return ResponseEntity.ok(Map.of("ok", true, "id", id, "repinned", repinned));
    }

    @DeleteMapping("/ai-models/{id}")
    public ResponseEntity<Map<String, Object>> aiModelsDelete(@PathVariable long id) {
        return deleteCascadeModel(id);
    }

    @PostMapping("/ai-models/{id}/test")
    public JsonNode aiModelsTest(@PathVariable long id) {
        return testCascadeModel(id);
    }

    @PostMapping("/ai-models/{id}/toggle")
    public ResponseEntity<Map<String, Object>> aiModelsToggle(@PathVariable long id,
                                                              @RequestBody ModelPatchRequest req) {
        return toggleCascadeModel(id, req);
    }

    @PostMapping("/ai-models/reorder")
    public Map<String, Object> aiModelsReorder(@RequestBody ReorderRequest req) {
        return reorderCascadeModels(req);
    }

    /**
     * Library-konformer Pfad — delegiert zu /cascade-settings und remapped
     * die Items in das von `@4dataclub/ki-models-ui` erwartete Format.
     *
     * Switcher-internes Format: `{key, valueMasked, configured}`.
     * Library-Format:          `{settingKey, valueMasked, configured, keySource?, ...}`.
     *
     * Ohne dieses Remapping rendert `<ki-api-keys-section>` Items mit
     * `settingKey === undefined` und der „Speichern"-Flow lässt sich nicht
     * auf eine konkrete Zeile beziehen.
     */
    @GetMapping("/api-keys")
    public List<Map<String, Object>> apiKeys() {
        // Nur Credential-Settings (key/token/secret/…) — Nicht-Key-Settings wie
        // logPromptSnippet gehoeren in die Privacy-Sektion (/settings), nicht
        // unter „Konfigurierte Keys".
        List<Map<String, Object>> source = modelSvc.listKeySettings();
        List<Map<String, Object>> out = new ArrayList<>(source.size());
        for (Map<String, Object> item : source) {
            Map<String, Object> mapped = new LinkedHashMap<>(item);
            if (!mapped.containsKey("settingKey") && mapped.containsKey("key")) {
                mapped.put("settingKey", mapped.get("key"));
            }
            // Library zeigt „Quelle"-Spalte (DB/ENV/fehlt) — Switcher kennt
            // ENV-Fallback nicht im selben Sinne, also liefern wir den
            // configured-Status auf die Library-Achse gemappt.
            mapped.putIfAbsent("keySource", Boolean.TRUE.equals(mapped.get("configured")) ? "db" : "missing");
            mapped.putIfAbsent("isDefault", false);
            out.add(mapped);
        }
        return out;
    }

    @PostMapping("/api-keys/setting/{key}")
    public Map<String, Object> apiKeysSetSetting(@PathVariable String key, @RequestBody CascadeSettingRequest req) {
        return setCascadeSetting(key, req);
    }

    /** Library-konformer Pfad — delegiert zu /cascade-cooldown-override. */
    @GetMapping("/cascade-config")
    public Map<String, Object> cascadeConfigGet() {
        return getCooldownOverride();
    }

    @PutMapping("/cascade-config")
    public Map<String, Object> cascadeConfigSet(@RequestBody CooldownOverrideRequest req) {
        return setCooldownOverride(req);
    }

    // ─── Quality-Stats (Library-Component <ki-models-quality-stats> v0.12.0) ──

    /**
     * Proxy für die Quality-Stats aus llm-cascade ≥ 0.7.2.
     *
     * Library-Vertrag: {@code GET /stats/quality?sortBy=<mode>} → {@code QualityStatRow[]}
     * mit pro Modell: id, provider, modelId, displayName, category, enabled,
     * score, tier ({@code top|ok|weak|kill|unknown}), tierIcon (★/◐/▽/✗/?),
     * successRate, avgChars, callsLast30d, kill.
     *
     * Default {@code sortBy=worst-first}: KILL-Kandidaten (Score &lt; 0.1)
     * stehen oben. Switcher hat keinen eigenen llm_call_log — wir delegieren
     * komplett an die Cascade die sich die Daten aus der gemeinsam genutzten
     * DB holt. Bei Cascade unreachable: leeres Array (graceful fallback).
     */
    @GetMapping("/stats/quality")
    public JsonNode statsQuality(
            @org.springframework.web.bind.annotation.RequestParam(name = "sortBy", required = false, defaultValue = "worst-first") String sortBy) {
        return cascade.getQualityStats(sortBy);
    }

    /**
     * Performance-Stats pro Modell (Library v0.14.0 / Cascade ≥ 0.7.6).
     * Wird vom <ki-models-performance>-Component aufgerufen.
     */
    @GetMapping("/stats/performance")
    public JsonNode statsPerformance(
            @org.springframework.web.bind.annotation.RequestParam(name = "sortBy", required = false, defaultValue = "calls-desc") String sortBy) {
        return cascade.getPerformance(sortBy);
    }

    /**
     * Cooldown + Auto-Disable State pro Modell. Wird vom
     * <ki-models-cooldown-state>-Component im Auto-Refresh-Intervall
     * (30s default) aufgerufen.
     */
    @GetMapping("/cooldown-state")
    public JsonNode cooldownState() {
        return cascade.getCooldownStateList();
    }

    /**
     * Letzte Delegations-Calls für {@code <ki-delegation-live>} (Library
     * v0.17.0). Proxy zu llm-cascade GET /api/stats/calls; bei Cascade
     * unreachable liefert der Client ein leeres Array (kein Crash).
     */
    @GetMapping("/stats/calls")
    public JsonNode statsCalls() {
        return cascade.getDelegationCalls();
    }

    // ─── Shared-Analytics-Proxies (Library v0.18.0 / Cascade ≥ 0.9) ──────────

    /**
     * Erfolgs-Trend für {@code <ki-call-overview>}. Proxy zu llm-cascade
     * GET /api/stats/trend; Leer-Array bei Cascade unreachable.
     */
    @GetMapping("/stats/trend")
    public JsonNode statsTrend(
            @org.springframework.web.bind.annotation.RequestParam(name = "days", required = false, defaultValue = "30") int days) {
        return cascade.getStatsTrend(days);
    }

    /**
     * KI-Calls-Totals für {@code <ki-call-overview>}. Proxy zu llm-cascade
     * GET /api/stats/totals; Leer-Objekt bei Cascade unreachable.
     */
    @GetMapping("/stats/totals")
    public JsonNode statsTotals() {
        return cascade.getStatsTotals();
    }

    /**
     * Failover-Aufschlüsselung für {@code <ki-failover-analytics>}. Proxy zu
     * llm-cascade GET /api/stats/failover-breakdown; Leer-Objekt bei
     * Cascade unreachable.
     */
    @GetMapping("/stats/failover-breakdown")
    public JsonNode statsFailoverBreakdown() {
        return cascade.getStatsFailoverBreakdown();
    }

    /**
     * Failover-Events-Timeline für {@code <ki-failover-analytics>}. Proxy zu
     * llm-cascade GET /api/stats/failover; Leer-Objekt
     * ({@code {recent:[],total30d:0}}) bei Cascade unreachable.
     */
    @GetMapping("/stats/failover")
    public JsonNode statsFailover() {
        return cascade.getStatsFailover();
    }

    // ─── Quality Auto-Disable Proxy (Library v0.12.1 / Cascade ≥ 0.7.3) ──────

    /**
     * Manueller Trigger für den Cascade-eigenen Auto-Disable-Job.
     * Wird vom Library-Component-Button {@code <ki-models-quality-stats>}
     * → "Auto-Disable jetzt" aufgerufen.
     */
    @PostMapping("/quality/run-auto-disable")
    public JsonNode qualityRunAutoDisable() {
        return cascade.runQualityAutoDisable();
    }

    /**
     * Config-Endpoint für Auto-Disable: Library nutzt das beim Mount um zu
     * entscheiden ob der Button überhaupt sichtbar gemacht wird. Bei
     * Cascade unreachable: enabled=false → Button bleibt versteckt.
     */
    @GetMapping("/quality/auto-disable-config")
    public JsonNode qualityAutoDisableConfig() {
        return cascade.getQualityAutoDisableConfig();
    }

    // ─── Preferred Category Toggle (v0.7.5) ─────────────────────────────────

    /**
     * Liest die aktuell vom User gewählte Kategorie (Switcher-UI Modus-Panel
     * „Cloud / Free"). Proxied direkt an die Cascade.
     */
    @GetMapping("/preferred-category")
    public JsonNode preferredCategory() {
        return cascade.getPreferredCategory();
    }

    /**
     * Setzt die Kategorie. Body: {@code {"category": "cloud"}} | {@code {"category": "free-only"}}
     * | {@code {"category": ""}} (Empty = zurueck zu Semantic Routing).
     */
    @PostMapping("/preferred-category")
    public Map<String, Object> setPreferredCategory(@RequestBody Map<String, Object> body) {
        String value = body == null || !(body.get("category") instanceof String s) ? "" : s;
        boolean ok = cascade.setPreferredCategory(value);
        return Map.of("ok", ok, "category", value);
    }

    // ─── Helpers ─────────────────────────────────────────────────────────────

    private static String mask(String k) {
        if (k == null || k.length() < 8) return "";
        return k.substring(0, 8) + "••••••••••••••••" + k.substring(k.length() - 4);
    }
}
