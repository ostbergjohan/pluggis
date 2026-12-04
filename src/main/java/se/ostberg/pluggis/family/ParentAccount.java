package se.ostberg.pluggis.family;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;

import java.time.Instant;

/** En förälders inloggning: e-post och lösenord (PBKDF2). */
@Entity
public class ParentAccount {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private Long familyId;

    @Column(length = 200, unique = true)
    private String email;

    @Column(length = 200)
    private String passwordHash;

    /** E-posten bekräftad via länken i mejlet. */
    private boolean verified;

    /** Engångslänk (bekräfta e-post eller nytt lösenord): bara hashen sparas. */
    @Column(length = 100)
    private String tokenHash;
    @Column(length = 10)
    private String tokenPurpose;
    private Instant tokenExpires;

    /** Ökas vid nytt lösenord och "logga ut överallt": gamla inloggningar slutar gälla. */
    private int sessionVersion;

    private Instant createdAt = Instant.now();
    private Instant lastLoginAt;

    protected ParentAccount() {
    }

    public ParentAccount(Long familyId, String email, String passwordHash) {
        this.familyId = familyId;
        this.email = email;
        this.passwordHash = passwordHash;
    }

    public Long getId() { return id; }
    public Long getFamilyId() { return familyId; }
    public String getEmail() { return email; }
    void setEmail(String email) { this.email = email; }
    String getPasswordHash() { return passwordHash; }
    void setPasswordHash(String hash) { this.passwordHash = hash; sessionVersion++; }
    public boolean isVerified() { return verified; }
    void setVerified(boolean v) { this.verified = v; }
    String getTokenHash() { return tokenHash; }
    String getTokenPurpose() { return tokenPurpose; }
    Instant getTokenExpires() { return tokenExpires; }

    void setToken(String hash, String purpose, Instant expires) {
        this.tokenHash = hash;
        this.tokenPurpose = purpose;
        this.tokenExpires = expires;
    }

    public int getSessionVersion() { return sessionVersion; }
    void bumpSessionVersion() { sessionVersion++; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getLastLoginAt() { return lastLoginAt; }
    void loggedIn() { lastLoginAt = Instant.now(); }
}
