/*
 *   Copyright 2026 Spicule Ltd
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 */
package org.saiku.service.schedule.alert;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;

/**
 * SSRF gate for a threshold-alert webhook URL (saiku#1098). The URL is <b>admin-authored</b> (it comes
 * off the alert's job payload, which only an admin can create), never a request-time host from an
 * untrusted source — so this is defence-in-depth, not the only line. It still fails closed:
 *
 * <ul>
 *   <li><b>https only</b> — plaintext http is rejected (alert payloads describe business data; don't
 *       leak them over the wire).</li>
 *   <li><b>No internal / loopback / link-local / private / wildcard host</b> — a literal IP or a
 *       hostname that resolves into any of those ranges is rejected, closing the classic
 *       "webhook → 169.254.169.254 metadata endpoint / 127.0.0.1 / 10.x internal service" SSRF.</li>
 *   <li><b>No credentials in the authority</b> — keep the surface boring.</li>
 * </ul>
 *
 * <p>Validation happens at alert-create / parse time and again immediately before the POST. The
 * literal / syntactic checks never touch the network; the address-range check resolves the host once
 * (via an injectable {@link HostResolver} seam so tests stay hermetic). A host that does not resolve is
 * rejected — a webhook that can't be reached is not a usable target.
 */
public final class WebhookUrlValidator {

    private WebhookUrlValidator() {}

    /**
     * Seam so other gates (outbound MCP registration, saiku#2542) and tests can validate
     * resolving-range logic without live DNS.
     */
    @FunctionalInterface
    public interface HostResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private static final HostResolver DNS = InetAddress::getAllByName;

    /**
     * Outcome of a successful validation: the parsed target plus the exact set of addresses the host
     * resolved to at check time. The addresses are the ones every one of which passed the SSRF
     * range-check — callers that want to shrink the DNS-rebinding TOCTOU window re-validate against a
     * fresh resolution immediately before connecting (see {@link WebhookAlertChannel}).
     */
    public record ValidatedTarget(URI uri, InetAddress[] addresses) {}

    /**
     * Validate {@code url} for use as an alert webhook target, resolving the host against live DNS.
     * Returns the parsed {@link URI} on success; throws {@link IllegalArgumentException} with a short
     * reason on any failure.
     */
    public static URI validate(String url) {
        return validate(url, DNS);
    }

    /**
     * As {@link #validate(String)} but also returns the validated addresses so the caller can pin /
     * re-check the connection against them. Uses live DNS.
     */
    public static ValidatedTarget validateResolved(String url) {
        return validateResolved(url, DNS);
    }

    /**
     * As {@link #validate(String)} but with a pluggable resolver — public so the outbound MCP
     * registration gate (saiku#2542) applies the SAME rule set rather than re-deriving it.
     */
    public static URI validate(String url, HostResolver resolver) {
        return validateResolved(url, resolver).uri();
    }

    /**
     * saiku#2542 (review of PR #2580): every check that needs NO DNS — https scheme, no
     * userinfo, host present, non-canonical numeric IPv4 encoding, blocked internal names,
     * and the byte-level range check on IP literals. Returns the parsed target; the
     * returned {@code addresses} is non-null ONLY for an IP literal (which never needs
     * DNS) and {@code null} when the host still needs resolution. Registration-time gates
     * use this so a parse failure means the config is wrong, not that DNS was briefly
     * down; the resolve-and-range check re-runs immediately before every send.
     */
    public static ValidatedTarget validateSyntax(String url) {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("webhook url is required");
        }
        URI uri;
        try {
            uri = new URI(url.trim());
        } catch (Exception e) {
            throw new IllegalArgumentException("webhook url is not a valid URI");
        }
        String scheme = uri.getScheme();
        if (scheme == null || !scheme.toLowerCase(Locale.ROOT).equals("https")) {
            throw new IllegalArgumentException("webhook url must use https");
        }
        if (uri.getUserInfo() != null) {
            throw new IllegalArgumentException("webhook url must not contain credentials");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("webhook url must have a host");
        }
        String lowerHost = host.toLowerCase(Locale.ROOT);
        // Obfuscated numeric-IPv4 forms (a bare decimal/octal/hex integer, or fewer-than-four or
        // 0x-/0-prefixed dotted parts) are rejected outright BEFORE any other check: they have no
        // legitimate use in an admin webhook URL, and JDK resolvers parse them inconsistently, so we
        // cannot safely trust a byte-level range check on them (saiku#1846). We detect them explicitly
        // rather than leaning on the incidental "no-dot ⇒ blocked" rule. Only the canonical dotted-quad
        // passes below.
        if (isObfuscatedNumericIpv4(lowerHost)) {
            throw new IllegalArgumentException("webhook url host is a non-canonical numeric address encoding");
        }
        // Reject obvious internal names / literals outright without needing DNS (fast fail + covers
        // unresolvable ones, and closes an IP literal even when the resolver is a no-op in tests).
        if (isBlockedHostName(lowerHost)) {
            throw new IllegalArgumentException("webhook url host is not allowed (internal / loopback)");
        }
        if (isIpLiteral(lowerHost)) {
            // A literal address never needs DNS — check the bytes directly.
            InetAddress literal;
            try {
                literal = InetAddress.getByName(host);
            } catch (UnknownHostException e) {
                throw new IllegalArgumentException("webhook url host is not a valid address");
            }
            if (isBlockedAddress(literal)) {
                throw new IllegalArgumentException("webhook url resolves to a non-routable / internal address");
            }
            return new ValidatedTarget(uri, new InetAddress[] {literal});
        }
        return new ValidatedTarget(uri, null);
    }

    /** As {@link #validateResolved(String)} but with a pluggable resolver (also for tests). */
    public static ValidatedTarget validateResolved(String url, HostResolver resolver) {
        ValidatedTarget syntax = validateSyntax(url);
        if (syntax.addresses() != null) {
            // An IP literal never needs DNS — the byte-level check already ran in validateSyntax.
            return syntax;
        }
        URI uri = syntax.uri();
        String host = uri.getHost();
        // Resolve and reject any address in a loopback / link-local / site-local / private / wildcard range.
        InetAddress[] addresses;
        try {
            addresses = resolver.resolve(host);
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("webhook url host does not resolve");
        }
        if (addresses == null || addresses.length == 0) {
            throw new IllegalArgumentException("webhook url host does not resolve");
        }
        for (InetAddress addr : addresses) {
            if (isBlockedAddress(addr)) {
                throw new IllegalArgumentException("webhook url resolves to a non-routable / internal address");
            }
        }
        return new ValidatedTarget(uri, addresses.clone());
    }

    /** True when {@code url} passes {@link #validate(String)} without throwing. */
    public static boolean isValid(String url) {
        return isValid(url, DNS);
    }

    /** As {@link #isValid(String)} but with a pluggable resolver (visible for tests). */
    static boolean isValid(String url, HostResolver resolver) {
        try {
            validate(url, resolver);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * saiku#1918 (17b): public because the SMTP wizard gate ({@code org.saiku.service.mail.SmtpHostValidator})
     * must apply the SAME host rules as the webhook gate rather than re-deriving (and eventually
     * diverging from) a second copy of "which addresses are internal".
     */
    public static boolean isBlockedHostName(String host) {
        if (host.equals("localhost") || host.endsWith(".localhost") || host.endsWith(".local")) {
            return true;
        }
        // Common cloud metadata endpoints by literal / name.
        if (host.equals("169.254.169.254") || host.equals("metadata.google.internal")) {
            return true;
        }
        // A bare hostname with no dot is almost always an internal short name (but an IP literal may be dotless in v6).
        return !host.contains(".") && !isIpLiteral(host);
    }

    private static final java.util.regex.Pattern DOTTED_QUAD =
            java.util.regex.Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");

    /** Public for the shared SSRF rule set — see {@link #isBlockedHostName(String)}. */
    public static boolean isIpLiteral(String host) {
        // Canonical dotted-quad, or any v6 (URI.getHost strips brackets, so a colon means v6).
        return DOTTED_QUAD.matcher(host).matches() || host.contains(":");
    }

    /**
     * Detects the alternate / obfuscated IPv4 encodings that let an internal address masquerade as a
     * hostname — a bare decimal integer ({@code 2130706433} == 127.0.0.1), a hex value
     * ({@code 0x7f000001}), an octal-prefixed octet ({@code 0177.0.0.1}), or a fewer-than-four dotted
     * form ({@code 127.1}). The canonical four-part decimal dotted-quad is deliberately <b>excluded</b>
     * (that is a legitimate literal handled by {@link #isIpLiteral}); everything else numeric here is
     * rejected outright by the caller rather than trusted to a resolver that parses these inconsistently.
     */
    public static boolean isObfuscatedNumericIpv4(String host) {
        if (host.isEmpty() || host.endsWith(".") || host.contains(":")) {
            return false;
        }
        String[] parts = host.split("\\.", -1);
        if (parts.length > 4) {
            return false;
        }
        boolean anyNonDecimalOrShort = parts.length != 4;
        for (String part : parts) {
            NumericPart kind = classifyNumericPart(part);
            if (kind == NumericPart.NOT_NUMERIC) {
                return false; // a real hostname label — not a numeric literal at all
            }
            if (kind != NumericPart.PLAIN_DECIMAL) {
                anyNonDecimalOrShort = true; // hex or octal encoding present
            }
        }
        // All parts numeric. If it's a canonical 4-part plain-decimal quad, isIpLiteral handles it and
        // this returns false; any other numeric shape (short, hex, octal, single-integer) is obfuscated.
        return anyNonDecimalOrShort;
    }

    private enum NumericPart {
        NOT_NUMERIC,
        PLAIN_DECIMAL,
        OCTAL,
        HEX
    }

    private static NumericPart classifyNumericPart(String part) {
        if (part.isEmpty()) {
            return NumericPart.NOT_NUMERIC;
        }
        String p = part.toLowerCase(Locale.ROOT);
        try {
            if (p.startsWith("0x")) {
                if (p.length() == 2) {
                    return NumericPart.NOT_NUMERIC;
                }
                Long.parseLong(p.substring(2), 16);
                return NumericPart.HEX;
            }
            if (p.length() > 1 && p.charAt(0) == '0') {
                Long.parseLong(p.substring(1), 8);
                return NumericPart.OCTAL;
            }
            Long.parseLong(p, 10);
            return NumericPart.PLAIN_DECIMAL;
        } catch (NumberFormatException e) {
            return NumericPart.NOT_NUMERIC;
        }
    }

    /** Package-visible so the alert channel can re-check a freshly-resolved address before sending.
     *  Public so the SMTP wizard gate shares one definition of "internal address". */
    public static boolean isBlockedAddress(InetAddress addr) {
        if (addr.isLoopbackAddress()
                || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress()
                || addr.isAnyLocalAddress()
                || addr.isMulticastAddress()) {
            return true;
        }
        byte[] a = addr.getAddress();
        // IPv4 extras site-local doesn't cover: 100.64/10 (CGNAT) and 0.0.0.0/8 ("this host").
        if (a.length == 4) {
            int b0 = a[0] & 0xff;
            int b1 = a[1] & 0xff;
            if (b0 == 100 && b1 >= 64 && b1 <= 127) {
                return true; // 100.64.0.0/10 carrier-grade NAT
            }
            if (b0 == 0) {
                return true; // 0.0.0.0/8 "this host"
            }
            if (b0 == 198 && (b1 == 18 || b1 == 19)) {
                return true; // 198.18.0.0/15 benchmarking, used inside networks
            }
            if (b0 == 192 && b1 == 0 && a[2] == 0) {
                return true; // 192.0.0.0/24 protocol assignments
            }
            if (b0 >= 240) {
                return true; // 240.0.0.0/4 reserved, and broadcast
            }
        }
        // IPv6 extras: unique-local fc00::/7 (ULA is not flagged by isSiteLocalAddress)
        // and the transition-mechanism ranges that tunnel an IPv4 target inside an IPv6
        // literal (saiku#2550g) — NAT64, 6to4 and IPv4-compatible. In each the trailing
        // 4 bytes are an IPv4 address an IPv6-literal SSRF can smuggle past a naive
        // "is it IPv6? skip IPv4 checks" gate, so re-run the IPv4 checks on the embedded
        // bytes (and block NAT64's 96-bit prefix wholesale: its /96 is only ever used to
        // synthesise addresses from DNS64 answers, never a legitimate webhook target).
        if (a.length == 16) {
            int b0 = a[0] & 0xff;
            if ((b0 & 0xfe) == 0xfc) {
                return true; // fc00::/7
            }
            // NAT64 64:ff9b::/96
            if (b0 == 0x00
                    && (a[1] & 0xff) == 0x64
                    && (a[2] & 0xff) == 0xff
                    && (a[3] & 0xff) == 0x9b
                    && (a[4] & 0xff) == 0
                    && (a[5] & 0xff) == 0
                    && (a[6] & 0xff) == 0
                    && (a[7] & 0xff) == 0
                    && (a[8] & 0xff) == 0
                    && (a[9] & 0xff) == 0
                    && (a[10] & 0xff) == 0
                    && (a[11] & 0xff) == 0) {
                return true;
            }
            // NAT64 inside a network, 64:ff9b:1::/48
            if (b0 == 0x00
                    && (a[1] & 0xff) == 0x64
                    && (a[2] & 0xff) == 0xff
                    && (a[3] & 0xff) == 0x9b
                    && a[4] == 0
                    && a[5] == 1) {
                return true;
            }
            // 6to4 2002::/16 — the embedded IPv4 sits in bytes 2..5.
            if (b0 == 0x20 && (a[1] & 0xff) == 0x02) {
                return blockedEmbeddedIpv4(a[2], a[3], a[4], a[5]);
            }
            // IPv4-compatible ::a.b.c.d — the first 12 bytes are all zero and the
            // last 4 are an IPv4 address (never mind deprecated, it still parses).
            boolean first12Zero = true;
            for (int i = 0; i < 12; i++) {
                if ((a[i] & 0xff) != 0) {
                    first12Zero = false;
                    break;
                }
            }
            if (first12Zero) {
                return blockedEmbeddedIpv4(a[12], a[13], a[14], a[15]);
            }
        }
        return false;
    }

    /** The IPv4 checks of {@link #isBlockedAddress} applied to an embedded IPv4 address. */
    private static boolean blockedEmbeddedIpv4(byte b0, byte b1, byte b2, byte b3) {
        try {
            return isBlockedAddress(InetAddress.getByAddress(new byte[] {b0, b1, b2, b3}));
        } catch (java.net.UnknownHostException e) {
            // Four bytes always form a valid InetAddress; unreachable.
            return true;
        }
    }
}
