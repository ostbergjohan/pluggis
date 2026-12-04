package se.ostberg.pluggis.config;

import org.junit.jupiter.api.Test;
import se.ostberg.pluggis.family.FamilyService;
import se.ostberg.pluggis.family.ParentAccount;
import se.ostberg.pluggis.family.Passwords;
import se.ostberg.pluggis.settings.SettingsService;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AdminAuthTest {

    @Test
    void losenordHashasOchKontrolleras() {
        String h = Passwords.hash("hemligt123");
        assertThat(Passwords.check("hemligt123", h)).isTrue();
        assertThat(Passwords.check("hemligt124", h)).isFalse();
        assertThat(Passwords.check("hemligt123", null)).isFalse();
        assertThatThrownBy(() -> Passwords.hash("kort")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void cookieGallerForKontotOchVersionen() {
        Map<String, String> store = new HashMap<>();
        SettingsService settings = mock(SettingsService.class);
        when(settings.get(anyString())).thenAnswer(i -> Optional.ofNullable(store.get(i.<String>getArgument(0))));
        doAnswer(i -> store.put(i.getArgument(0), i.getArgument(1))).when(settings).put(anyString(), anyString());
        FamilyService families = mock(FamilyService.class);
        ParentAccount acc = mock(ParentAccount.class);
        when(acc.getId()).thenReturn(7L);
        when(acc.getSessionVersion()).thenReturn(2);
        // Bara konto 7 med version 2 är giltigt (ny version = utloggad)
        when(families.activeAccount(anyLong(), anyInt())).thenAnswer(i ->
                i.<Long>getArgument(0) == 7L && i.<Integer>getArgument(1) == 2 ? Optional.of(acc) : Optional.empty());
        AdminAuth a = new AdminAuth(settings, families);

        String s = a.newSession(acc);
        assertThat(a.account(s)).contains(acc);
        assertThat(a.validCookieHeader("x=1; " + AdminAuth.COOKIE + "=" + s)).isTrue();
        assertThat(a.valid(s + "x")).isFalse();
        // Någon som byter konto-id i cookien: signaturen stämmer inte
        assertThat(a.valid("8" + s.substring(1))).isFalse();
        // Utgången
        String[] p = s.split("\\.");
        assertThat(a.valid(p[0] + "." + p[1] + ".1." + p[3])).isFalse();
        when(acc.getSessionVersion()).thenReturn(3);
        assertThat(a.valid(a.newSession(acc))).isFalse();   // version 3 räknas inte som inloggad i mocken
    }
}
