package se.ostberg.pluggis.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Adresser: {@code /} är elevchatten (samma som {@code /chat.html}, som finns kvar), {@code /admin} är föräldravyn.
 * {@code /index.html} pekar vidare till {@code /admin} så att gamla bokmärken till föräldravyn fungerar.
 */
@Configuration
public class WebRoutes implements WebMvcConfigurer {

    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        // Startsidan: elev (kod) eller förälder (logga in / skapa konto). Elevappen ligger på /elev.
        registry.addViewController("/").setViewName("forward:/start.html");
        registry.addViewController("/elev").setViewName("forward:/chat.html");
        registry.addRedirectViewController("/elev/", "/elev");
        registry.addViewController("/admin").setViewName("forward:/admin.html");
        registry.addRedirectViewController("/admin/", "/admin");
        registry.addRedirectViewController("/index.html", "/admin");
    }
}
