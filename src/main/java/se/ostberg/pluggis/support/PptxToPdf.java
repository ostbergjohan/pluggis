package se.ostberg.pluggis.support;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Gör om en PowerPoint (.pptx) till PDF med LibreOffice (soffice, utan skärm), så att Claude ser bilderna som de ser
 * ut – diagram, figurer, foton och text. Finns inte LibreOffice (t.ex. när man kör utan Docker) blir det tomt, och
 * då läses bara texten ur filen.
 */
final class PptxToPdf {

    private static final Logger log = LoggerFactory.getLogger(PptxToPdf.class);
    private static final long TIMEOUT_SECONDS = 90;

    /** Kan stängas av (tester, eller PLUGGIS_PPTX_PDF=false). */
    static volatile boolean enabled = !"false".equalsIgnoreCase(System.getenv("PLUGGIS_PPTX_PDF"));

    private static volatile String soffice;
    private static volatile boolean looked;

    private PptxToPdf() {
    }

    /** PDF:en, eller tomt om LibreOffice saknas, tar för lång tid eller misslyckas. */
    static Optional<byte[]> convert(byte[] pptx) {
        String exe = enabled ? soffice() : null;
        if (exe == null) {
            return Optional.empty();
        }
        Path dir = null;
        long start = System.nanoTime();
        try {
            dir = Files.createTempDirectory("pluggis-pptx-");
            Path in = dir.resolve("bilder.pptx");
            Files.write(in, pptx);
            // Egen profil per körning: flera uppladdningar samtidigt krockar annars i LibreOffices profillås
            Path profile = dir.resolve("profil");
            Process p = new ProcessBuilder(exe, "-env:UserInstallation=" + profile.toUri(), "--headless", "--norestore",
                    "--convert-to", "pdf", "--outdir", dir.toString(), in.toString())
                    .redirectErrorStream(true)
                    .redirectOutput(dir.resolve("logg.txt").toFile())
                    .start();
            if (!p.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                log.warn("PowerPoint → PDF tog mer än {} s – läser bara texten", TIMEOUT_SECONDS);
                return Optional.empty();
            }
            Path out = dir.resolve("bilder.pdf");
            if (p.exitValue() != 0 || !Files.exists(out) || Files.size(out) == 0) {
                log.warn("PowerPoint → PDF misslyckades (kod {}): {} – läser bara texten", p.exitValue(),
                        tail(dir.resolve("logg.txt")));
                return Optional.empty();
            }
            byte[] pdf = Files.readAllBytes(out);
            log.info("PowerPoint → PDF: {} kB → {} kB på {} ms", pptx.length / 1024, pdf.length / 1024,
                    (System.nanoTime() - start) / 1_000_000);
            return Optional.of(pdf);
        } catch (IOException e) {
            log.warn("PowerPoint → PDF gick inte: {} – läser bara texten", e.toString());
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } finally {
            delete(dir);
        }
    }

    /** soffice eller libreoffice i PATH (letas upp en gång). */
    private static String soffice() {
        if (!looked) {
            String path = System.getenv("PATH");
            for (String name : List.of("soffice", "libreoffice")) {
                for (String d : (path == null ? "" : path).split(File.pathSeparator)) {
                    File f = new File(d, name);
                    if (soffice == null && f.canExecute()) {
                        soffice = f.getAbsolutePath();
                    }
                }
            }
            looked = true;
            log.info(soffice == null ? "LibreOffice saknas – PowerPoint läses som text (bilder och diagram kommer inte med)"
                    : "LibreOffice hittat ({}) – PowerPoint görs om till PDF", soffice);
        }
        return soffice;
    }

    private static String tail(Path file) {
        try {
            String s = Files.readString(file).strip();
            return s.length() > 300 ? s.substring(s.length() - 300) : s;
        } catch (IOException e) {
            return "";
        }
    }

    private static void delete(Path dir) {
        if (dir == null) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException ignored) {
            // temporärt – städas av systemet annars
        }
    }
}
