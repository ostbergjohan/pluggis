package se.ostberg.pluggis.family;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;

import java.time.Instant;

/**
 * En familj: föräldrakonton, elever, egna inställningar och egna nycklar till Claude och Azure.
 * Ägaren (den som kör servern) godkänner nya familjer innan de kan logga in.
 */
@Entity
public class Family {

    public enum Status { PENDING, ACTIVE, DISABLED }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(length = 80)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(length = 10)
    private Status status = Status.PENDING;

    /** Ägarens familj: får använda .env-nycklarna och Claude Code-abonnemanget, och ser ägarsidorna. */
    private boolean owner;

    /** Krypterade med {@link SecretBox}. */
    @Column(length = 600)
    private String claudeKey;
    @Column(length = 600)
    private String azureKey;
    @Column(length = 40)
    private String azureRegion;
    /** Google-tjänstekontots JSON-nyckel (för att lägga ut planen i elevernas Google-kalendrar), krypterad. */
    @Column(length = 8000)
    private String googleKey;

    private Instant createdAt = Instant.now();
    private Instant approvedAt;

    protected Family() {
    }

    public Family(String name, boolean owner) {
        this.name = name;
        this.owner = owner;
        if (owner) {
            this.status = Status.ACTIVE;
            this.approvedAt = Instant.now();
        }
    }

    public Long getId() { return id; }
    public String getName() { return name == null ? "" : name; }
    public void setName(String name) { this.name = name; }
    public Status getStatus() { return status; }
    public boolean isOwner() { return owner; }
    public boolean isActive() { return status == Status.ACTIVE; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getApprovedAt() { return approvedAt; }

    public void approve() {
        status = Status.ACTIVE;
        approvedAt = Instant.now();
    }

    public void disable() {
        if (!owner) {
            status = Status.DISABLED;
        }
    }

    String getClaudeKey() { return claudeKey; }
    void setClaudeKey(String sealed) { this.claudeKey = sealed; }
    String getAzureKey() { return azureKey; }
    void setAzureKey(String sealed) { this.azureKey = sealed; }
    public String getAzureRegion() { return azureRegion; }
    String getGoogleKey() { return googleKey; }
    void setGoogleKey(String sealed) { this.googleKey = sealed; }
    void setAzureRegion(String region) { this.azureRegion = region; }
}
