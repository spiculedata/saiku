/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.mcp.outbound;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.InetAddress;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.saiku.datasources.connection.encrypt.CryptoUtil;
import org.saiku.service.schedule.alert.WebhookUrlValidator;

/**
 * Parses a {@link McpOutboundServer} from its on-disk JSON representation.
 *
 * <p>Mirrors {@code AgentSpaceParser}: every failure surfaces as {@link ParseException} with a
 * stable {@link ParseException#code()}, unknown top-level keys are rejected, and on-disk secrets
 * are decrypted here (via {@link CryptoUtil}, the same at-rest encryption datasource passwords use)
 * so every other layer only ever sees plaintext or ciphertext, never both.
 *
 * <p>On-disk shape:
 *
 * <pre>{@code
 * {
 *   "id": "notion",
 *   "name": "Notion workspace",
 *   "url": "https://mcp.notion.com/mcp",
 *   "authHeaderName": "Authorization",
 *   "authHeaderValue": "v2:...(AES-256-GCM ciphertext, written by the registry on save)...",
 *   "enabledTools": ["search_docs", "get_page"]
 * }
 * }</pre>
 *
 * <p>{@code authHeaderName} / {@code authHeaderValue} are optional together — a server with no
 * credential (an open internal endpoint) omits both. {@code enabledTools} defaults to empty
 * (nothing enabled — see {@link McpOutboundServer}). {@code preTrusted} (saiku#2585) defaults to
 * false: model-chosen calls to the server wait for user confirmation unless an admin says otherwise.
 *
 * <p>saiku#2542: {@code url} gets the SAME gate as the alert webhooks (https only, no credentials
 * in the authority, no loopback / link-local / private / otherwise-internal address — resolved
 * through an injectable {@link WebhookUrlValidator.HostResolver} so tests stay hermetic), and
 * {@code authHeaderName} must be a legal, non-restricted HTTP header name: a restricted name
 * such as {@code Host} is refused at save/parse time instead of throwing on every discovery
 * attempt.
 */
public final class McpOutboundServerParser {

    private static final Pattern VALID_ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,63}");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private McpOutboundServerParser() {}

    /** Default resolver — live DNS, the same posture the alert-webhook gate uses. */
    public static final WebhookUrlValidator.HostResolver DNS = InetAddress::getAllByName;

    public static McpOutboundServer parse(String source, String json) throws ParseException {
        return parse(source, json, DNS);
    }

    /** As {@link #parse(String, String)} but with a pluggable resolver (tests stay hermetic). */
    public static McpOutboundServer parse(String source, String json, WebhookUrlValidator.HostResolver resolver)
            throws ParseException {
        if (json == null || json.isBlank()) {
            throw new ParseException("EMPTY_SERVER", source, "file is empty");
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(json);
        } catch (IOException e) {
            throw new ParseException("MALFORMED_JSON", source, "not valid JSON: " + e.getMessage());
        }
        if (root == null || !root.isObject()) {
            throw new ParseException("MALFORMED_JSON", source, "top-level must be a JSON object");
        }

        String id = requireString(root, "id", source);
        if (!VALID_ID.matcher(id).matches()) {
            throw new ParseException(
                    "INVALID_ID",
                    source,
                    "server id '" + id + "' must match [a-z0-9][a-z0-9-]{0,63} (kebab-case, 1-64 chars)");
        }
        String name = requireString(root, "name", source);
        String url = requireString(root, "url", source);
        validateUrl(url, source, resolver);

        String authHeaderName = optionalString(root, "authHeaderName", source);
        String encryptedValue = optionalString(root, "authHeaderValue", source);
        if ((authHeaderName == null) != (encryptedValue == null)) {
            throw new ParseException(
                    "INCOMPLETE_AUTH",
                    source,
                    "authHeaderName and authHeaderValue must be set together, or both omitted");
        }
        if (authHeaderName != null) {
            validateAuthHeaderName(authHeaderName, source);
        }
        String authHeaderValue = null;
        if (encryptedValue != null) {
            try {
                authHeaderValue = CryptoUtil.decrypt(encryptedValue);
            } catch (RuntimeException e) {
                // Never echo the ciphertext or the decrypt exception's message (may wrap key
                // material paths) into a client-facing error.
                throw new ParseException("BAD_CREDENTIAL", source, "authHeaderValue could not be decrypted");
            }
        }

        Set<String> enabledTools = readStringSet(root, "enabledTools", source);
        // saiku#2585: default OFF — absent/false both parse to false, so an existing registration
        // file keeps its confirmation-required behaviour after upgrade.
        boolean preTrusted = root.path("preTrusted").asBoolean(false);

        java.util.Map<String, String> approved = new java.util.HashMap<>();
        JsonNode approvals = root.path("approvedTools");
        if (!approvals.isMissingNode() && !approvals.isNull()) {
            if (!approvals.isObject()) {
                throw new ParseException("TYPE_MISMATCH", source, "field 'approvedTools' must be an object");
            }
            approvals
                    .fields()
                    .forEachRemaining(e -> approved.put(e.getKey(), e.getValue().asText()));
        }

        java.util.Iterator<String> fields = root.fieldNames();
        while (fields.hasNext()) {
            String f = fields.next();
            switch (f) {
                case "id":
                case "name":
                case "url":
                case "authHeaderName":
                case "authHeaderValue":
                case "enabledTools":
                case "preTrusted":
                case "approvedTools":
                    break;
                default:
                    throw new ParseException(
                            "UNKNOWN_FIELD",
                            source,
                            "unknown field '" + f
                                    + "' — allowed: id, name, url, authHeaderName, authHeaderValue, "
                                    + "enabledTools, preTrusted, approvedTools");
            }
        }
        return new McpOutboundServer(
                id, name, url, authHeaderName, authHeaderValue, enabledTools, preTrusted, approved, source);
    }

    /**
     * saiku#2542: outbound MCP URLs get the alert-webhook SSRF gate — https only (the credential
     * header must never travel over plaintext), no credentials in the authority, and no
     * loopback / link-local / private / otherwise-internal address (an admin-authored URL is
     * defence-in-depth, not a licence to reach the deployment's own network).
     *
     * <p>saiku#2542 (review of PR #2580): only the DNS-FREE checks run here. Resolving the host
     * live at scan time made a brief resolver outage (container start, resolver blip) put every
     * hostname-based registration into {@code errors} until someone edits a file — an
     * availability bug — and the address was never re-checked afterwards anyway. The
     * resolve-and-range check (plus the rebinding guard) now runs in {@link McpOutboundClient}
     * immediately before every send, the same shape {@link WebhookJsonSender} uses.
     */
    private static void validateUrl(String url, String source, WebhookUrlValidator.HostResolver resolver)
            throws ParseException {
        try {
            WebhookUrlValidator.validateSyntax(url);
        } catch (IllegalArgumentException e) {
            throw new ParseException("INVALID_URL", source, "url rejected: " + e.getMessage());
        }
    }

    /** Header names JDK HttpClient refuses (or that would corrupt the request framing). */
    private static final Set<String> RESTRICTED_HEADERS = Set.of(
            "connection",
            "content-length",
            "date",
            "expect",
            "from",
            "host",
            "transfer-encoding",
            "upgrade",
            "via",
            "warning");

    /**
     * saiku#2542: validate the credential header's NAME at save/parse time. JDK HttpClient throws
     * IllegalArgumentException for restricted header names — which surfaced as a discovery failure
     * on every call instead of a refusal at registration. A credential header must also be a legal
     * RFC 7230 token.
     */
    public static void validateAuthHeaderName(String name, String source) throws ParseException {
        if (name.isBlank() || !TOKEN.matcher(name).matches()) {
            throw new ParseException(
                    "INVALID_HEADER_NAME", source, "authHeaderName is not a legal HTTP header token: " + name);
        }
        if (RESTRICTED_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
            throw new ParseException(
                    "RESTRICTED_HEADER_NAME", source, "authHeaderName may not be a restricted header: " + name);
        }
    }

    /** RFC 7230 token characters. */
    private static final Pattern TOKEN = Pattern.compile("[!#$%&'*+\\-.^_`|~0-9A-Za-z]+");

    private static String requireString(JsonNode node, String field, String source) throws ParseException {
        JsonNode v = node.get(field);
        if (v == null || v.isNull()) {
            throw new ParseException("MISSING_FIELD", source, "required field '" + field + "' is missing");
        }
        if (!v.isTextual()) {
            throw new ParseException("TYPE_MISMATCH", source, "field '" + field + "' must be a string");
        }
        String s = v.asText();
        if (s.isBlank()) {
            throw new ParseException("BLANK_FIELD", source, "field '" + field + "' must be non-blank");
        }
        return s;
    }

    private static String optionalString(JsonNode node, String field, String source) throws ParseException {
        JsonNode v = node.get(field);
        if (v == null || v.isNull()) {
            return null;
        }
        if (!v.isTextual()) {
            throw new ParseException("TYPE_MISMATCH", source, "field '" + field + "' must be a string when present");
        }
        String s = v.asText();
        return s.isBlank() ? null : s;
    }

    private static Set<String> readStringSet(JsonNode node, String field, String source) throws ParseException {
        JsonNode v = node.get(field);
        if (v == null || v.isNull()) {
            return Set.of();
        }
        if (!v.isArray()) {
            throw new ParseException("TYPE_MISMATCH", source, "field '" + field + "' must be a JSON array of strings");
        }
        Set<String> out = new LinkedHashSet<>();
        int idx = 0;
        for (JsonNode entry : v) {
            if (!entry.isTextual()) {
                throw new ParseException(
                        "TYPE_MISMATCH", source, "field '" + field + "[" + idx + "]' must be a string");
            }
            String s = entry.asText();
            if (!s.isBlank()) {
                out.add(s);
            }
            idx++;
        }
        return out;
    }

    /** Structured server-parsing failure. */
    public static final class ParseException extends Exception {
        private final String code;
        private final String source;

        public ParseException(String code, String source, String message) {
            super(message);
            this.code = code;
            this.source = source;
        }

        public String code() {
            return code;
        }

        public String source() {
            return source;
        }
    }
}
