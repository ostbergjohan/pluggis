package se.ostberg.pluggis.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URI;
import java.util.Set;

/**
 * Skydd i webbläsaren för allt Pluggis skickar ut, och mot anrop från andra sajter:
 *
 * <ul>
 *   <li>Content-Security-Policy: bara Pluggis egna skript, bilder, ljud och anslutningar – inget från andra
 *       sajter, inga plugins, och sidan går inte att bädda in (clickjacking).</li>
 *   <li>Inga Referer-rubriker ut, ingen MIME-gissning, mikrofon och kamera bara för Pluggis själv.</li>
 *   <li>HSTS när sidan nås med https (t.ex. via Tailscale Funnel).</li>
 *   <li>Ändrande anrop (POST/PUT/DELETE) mot /api och /auth som kommer från en annan sajt (Origin-rubriken)
 *       nekas – extra skydd utöver cookien (SameSite=Strict).</li>
 * </ul>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class SecurityHeadersFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(SecurityHeadersFilter.class);
    private static final Set<String> CHANGING = Set.of("POST", "PUT", "PATCH", "DELETE");

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        String uri = req.getRequestURI();
        boolean api = uri.startsWith("/api/") || uri.startsWith("/auth/");
        if (api && CHANGING.contains(req.getMethod()) && !sameOrigin(req)) {
            log.warn("Nekat {} {} från en annan sajt (Origin {}) – adress {}", req.getMethod(), uri,
                    req.getHeader("Origin"), req.getRemoteAddr());
            res.sendError(HttpServletResponse.SC_FORBIDDEN, "Fel ursprung");
            return;
        }
        res.setHeader("Content-Security-Policy", "default-src 'self'; "
                + "script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; "
                + "img-src 'self' data: blob:; media-src 'self' data: blob:; font-src 'self' data:; "
                + "connect-src 'self' ws: wss:; worker-src 'self' blob:; manifest-src 'self'; "
                + "object-src 'none'; base-uri 'self'; form-action 'self'; frame-ancestors 'none'");
        res.setHeader("X-Frame-Options", "DENY");
        res.setHeader("X-Content-Type-Options", "nosniff");
        res.setHeader("Referrer-Policy", "no-referrer");
        res.setHeader("Permissions-Policy", "microphone=(self), camera=(self), geolocation=(), payment=(), usb=()");
        res.setHeader("Cross-Origin-Opener-Policy", "same-origin");
        if (req.isSecure()) {
            res.setHeader("Strict-Transport-Security", "max-age=31536000");
        }
        if (api) {
            res.setHeader("Cache-Control", "no-store");   // inga elevuppgifter i webbläsarens eller proxyns cache
        }
        chain.doFilter(req, res);
    }

    /**
     * Saknas Origin (Tab5, curl, äldre webbläsare) räknas det som samma ursprung; cookien är SameSite=Strict ändå.
     * Har en proxy skrivit om Host till den lokala adressen (127.0.0.1/localhost) går det inte att jämföra – då
     * släpps det igenom (SameSite-cookien skyddar fortfarande).
     */
    static boolean sameOrigin(HttpServletRequest req) {
        String origin = req.getHeader("Origin");
        if (origin == null || origin.isBlank() || "null".equals(origin)) {
            return origin == null || origin.isBlank();
        }
        String host = req.getHeader("X-Forwarded-Host");
        if (host == null || host.isBlank()) {
            host = req.getHeader("Host");
        }
        if (host != null && host.matches("(?i)(localhost|127\\.0\\.0\\.1)(:\\d+)?")) {
            return true;
        }
        try {
            URI o = URI.create(origin);
            String originHost = o.getHost() + (o.getPort() > 0 ? ":" + o.getPort() : "");
            return host != null && (host.equalsIgnoreCase(originHost)
                    || host.equalsIgnoreCase(o.getHost()) && defaultPort(o));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean defaultPort(URI o) {
        return o.getPort() == -1;
    }
}
