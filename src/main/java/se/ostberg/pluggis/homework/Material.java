package se.ostberg.pluggis.homework;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;

import java.time.Instant;
import java.util.List;

/** Studiematerial kopplat till en läxa eller ett prov (skärmdump, Word, PDF, text). */
@Entity
public class Material {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Vilken elev raden hör till – sätts och filtreras automatiskt av Hibernate. */
    @org.hibernate.annotations.TenantId
    @jakarta.persistence.Column(name = "student_key", length = 20)
    private String studentKey;

    private Long homeworkId;

    private String filename;

    private String kind;

    /** Kort sammanfattning av vad materialet tar upp. */
    @Column(length = 2000)
    private String summary;

    /** Texten i materialet (läst eller avläst av Claude) – används för flashkort och coachen. */
    @Column(length = 60000)
    private String text;

    private Instant createdAt = Instant.now();

    /** Finns en sparad sidbild (i MaterialImage, så att listor inte hämtar bilderna)? */
    private Boolean hasImage;

    @com.fasterxml.jackson.annotation.JsonIgnore
    private String imageType;

    /** Ordning inom en uppladdning (sida 1, 2 …). */
    private Integer page;

    /** Sidnumret som står tryckt på sidan i boken (t.ex. 182), om Claude kunde läsa det eller föräldern angett det. */
    private Integer bookPage;

    /** Sista sidan när fotot är ett uppslag (t.ex. 183 för 182–183), annars null. */
    private Integer bookPageTo;

    /** Sidans rubriker som Claude läst av, en per rad (null för äldre material – appen gissar då ur texten). */
    @Column(length = 2000)
    private String headings;

    /** Bokens egna frågor på sidan, en per rad ("" = läst, inga frågor; null = inte läst än). */
    @Column(length = 8000)
    private String bookQuestions;

    protected Material() {
    }

    public Material(Long homeworkId, String filename, String kind, String summary, String text) {
        this.homeworkId = homeworkId;
        this.filename = filename;
        this.kind = kind;
        this.summary = summary;
        this.text = text;
    }

    public Long getId() { return id; }
    public boolean isHasImage() { return Boolean.TRUE.equals(hasImage); }
    public String imageType() { return imageType; }
    public Integer getPage() { return page; }

    public void markImage(String type) {
        this.hasImage = true;
        this.imageType = type;
    }

    public void setPage(Integer page) {
        this.page = page;
    }
    public Integer getBookPage() { return bookPage; }
    public Integer getBookPageTo() { return bookPageTo; }

    public void setBookPage(Integer bookPage) {
        setBookPages(bookPage, null);
    }

    public List<String> getBookQuestions() {
        return bookQuestions == null || bookQuestions.isBlank() ? List.of() : List.of(bookQuestions.split("\n"));
    }

    @com.fasterxml.jackson.annotation.JsonIgnore
    public String getBookQuestionsRaw() {
        return bookQuestions;
    }

    public void setBookQuestions(List<String> list) {
        String joined = list == null ? "" : String.join("\n", list.stream().filter(java.util.Objects::nonNull)
                .map(s -> s.replace('\n', ' ').strip()).filter(s -> !s.isEmpty()).toList());
        this.bookQuestions = joined.length() > 7900 ? joined.substring(0, 7900) : joined;
    }

    public List<String> getHeadings() {
        return headings == null || headings.isBlank() ? List.of() : List.of(headings.split("\n"));
    }

    public void setHeadings(List<String> list) {
        if (list == null) {
            this.headings = null;
            return;
        }
        String joined = list.stream().filter(java.util.Objects::nonNull).map(String::strip)
                .filter(x -> !x.isEmpty()).map(x -> x.length() > 120 ? x.substring(0, 120) : x)
                .limit(8).collect(java.util.stream.Collectors.joining("\n"));
        this.headings = joined.isEmpty() ? null : joined;
    }

    /** Sidorna i boken: en sida (to = null) eller ett uppslag (t.ex. 182–183). Ogiltiga värden blir null. */
    public void setBookPages(Integer from, Integer to) {
        this.bookPage = from != null && from > 0 && from < 10000 ? from : null;
        this.bookPageTo = this.bookPage != null && to != null && to > this.bookPage && to < this.bookPage + 10 ? to : null;
    }
    public Long getHomeworkId() { return homeworkId; }
    public String getFilename() { return filename; }
    public String getKind() { return kind; }
    public String getSummary() { return summary; }
    public String getText() { return text; }
    public Instant getCreatedAt() { return createdAt; }
}
