package com.snoworca.tinyhttpd.http.filter;

import java.io.IOException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.snoworca.tinyhttpd.http.Filter;
import com.snoworca.tinyhttpd.http.FilterChain;
import com.snoworca.tinyhttpd.http.HttpException;
import com.snoworca.tinyhttpd.http.Request;
import com.snoworca.tinyhttpd.http.RequestWrapper;
import com.snoworca.tinyhttpd.http.Response;

/**
 * Applies {@code X-Forwarded-For}, {@code X-Forwarded-Proto}, {@code X-Forwarded-Host} and {@code X-Forwarded-Port}
 * (server name and port, used for example by {@code CsrfFilter}'s origin check) only when the direct peer
 * is a trusted proxy. The client address is the rightmost {@code X-Forwarded-For} entry that is not a trusted proxy.
 * Headers from untrusted peers are ignored, so clients cannot spoof their address; entries that are not IP addresses
 * are never used. A forwarded host must pass the server's host check, so name public hosts in
 * {@code TinyHttpd.Builder.allowedHosts} or in {@link #allowedHosts}.
 */
public final class ForwardedHeadersFilter implements Filter {

    private final Set<String> trusted;

    /** Checks forwarded hosts; null leaves them to the host check that ran before, if any. */
    private volatile HostAllowlistFilter hosts;

    /** @param trustedProxies proxy addresses as {@link Request#getRemoteAddr()} reports them */
    public ForwardedHeadersFilter(String... trustedProxies) {
        this.trusted = new HashSet<String>(Arrays.asList(trustedProxies));
    }

    /**
     * Refuses other {@code X-Forwarded-Host} names with 421, like {@link HostAllowlistFilter} does for {@code Host}.
     * These names replace the server's list, which applies by default (since 3.3.0) unless its host check is off.
     *
     * @param names public host names; IP literals and {@code localhost} always pass
     * @return this filter
     */
    public ForwardedHeadersFilter allowedHosts(String... names) {
        hosts = new HostAllowlistFilter(names);
        return this;
    }

    @Override
    public void doFilter(Request request, Response response, FilterChain chain) throws IOException, HttpException {
        if (!trusted.contains(request.getRemoteAddr())) {
            chain.doFilter(request, response);
            return;
        }
        String client = null;
        List<String> xff = request.getHeaders("X-Forwarded-For");
        outer:
        for (int i = xff.size() - 1; i >= 0; i--) {
            String[] hops = xff.get(i).split(",");
            for (int j = hops.length - 1; j >= 0; j--) {
                String hop = hops[j].trim();
                if (hop.isEmpty() || trusted.contains(hop)) {
                    continue;
                }
                String address = ipAddress(hop);
                if (address == null || !trusted.contains(address)) {
                    client = address; // null: the proxy's own address is more truthful than a made-up one
                    break outer;
                }
            }
        }
        final String remote = client;
        String proto = first(request.getHeader("X-Forwarded-Proto"));
        final String scheme = "https".equalsIgnoreCase(proto) ? "https" : "http".equalsIgnoreCase(proto) ? "http" : null;
        final String host = first(request.getHeader("X-Forwarded-Host"));
        final String port = first(request.getHeader("X-Forwarded-Port"));
        HostAllowlistFilter check = hosts;
        if (check == null) {
            check = (HostAllowlistFilter) request.getAttribute(HostAllowlistFilter.ATTRIBUTE);
        }
        if (check != null && host != null && !check.isAllowed(nameOf(host))) {
            throw new HttpException(421, "forwarded host not allowed");
        }
        chain.doFilter(new RequestWrapper(request) {

            @Override
            public String getRemoteAddr() {
                return remote != null ? remote : super.getRemoteAddr();
            }

            @Override
            public String getScheme() {
                return scheme != null ? scheme : super.getScheme();
            }

            @Override
            public boolean isSecure() {
                return scheme != null ? "https".equals(scheme) : super.isSecure();
            }

            @Override
            public String getServerName() {
                return host == null ? super.getServerName() : nameOf(host);
            }

            /** From the forwarded (else the own) Host, else X-Forwarded-Port, else the forwarded scheme's default. */
            @Override
            public int getServerPort() {
                if (host == null && port == null && scheme == null) {
                    return super.getServerPort();
                }
                String authority = host != null ? host : getHeader("Host");
                if (authority != null) {
                    String h = authority;
                    int colon = h.lastIndexOf(':');
                    if (colon > h.lastIndexOf(']')) {
                        int p = parsePort(h.substring(colon + 1));
                        if (p > 0) {
                            return p;
                        }
                    }
                }
                int p = port != null ? parsePort(port) : -1;
                if (p > 0) {
                    return p;
                }
                return "https".equals(getScheme()) ? 443 : 80;
            }
        }, response);
    }

    /** @return the first element of a comma-separated header, or null if it is missing or empty */
    private static String first(String header) {
        if (header == null) {
            return null;
        }
        int comma = header.indexOf(',');
        String v = (comma < 0 ? header : header.substring(0, comma)).trim();
        return v.isEmpty() ? null : v;
    }

    /** @return the authority without its port */
    private static String nameOf(String authority) {
        int colon = authority.lastIndexOf(':');
        return colon > authority.lastIndexOf(']') ? authority.substring(0, colon) : authority;
    }

    /** @return the address of a hop, which some proxies write with a port or in brackets, or null if it is none */
    private static String ipAddress(String hop) {
        boolean bareV6 = !hop.startsWith("[") && hop.indexOf(':') != hop.lastIndexOf(':');
        String h = bareV6 ? "[" + hop + "]" : nameOf(hop);
        if (!HostAllowlistFilter.isIpLiteral(h)) {
            return null;
        }
        return h.startsWith("[") ? h.substring(1, h.length() - 1) : h;
    }

    /** @return the port, or -1 unless 1-65535 in digits */
    private static int parsePort(String s) {
        if (s.isEmpty() || s.length() > 5) {
            return -1;
        }
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) < '0' || s.charAt(i) > '9') {
                return -1;
            }
        }
        int p = Integer.parseInt(s);
        return p >= 1 && p <= 65535 ? p : -1;
    }
}
