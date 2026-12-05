package se.ostberg.pluggis.device;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.Set;

/** Vilka enheter som är anslutna just nu – används av webbgränssnittet. */
@RestController
@RequestMapping("/api/devices")
public class DeviceController {

    private final DeviceRegistry registry;
    private final se.ostberg.pluggis.student.StudentService students;

    public DeviceController(DeviceRegistry registry, se.ostberg.pluggis.student.StudentService students) {
        this.registry = registry;
        this.students = students;
    }

    /** Anslutna enheter – bara den egna familjens (ägaren ser även okända, t.ex. simulatorn). */
    @GetMapping
    public Map<String, Set<String>> connected() {
        return Map.of("connected", mine(registry.connected()), "tab5", mine(registry.tab5Connected()));
    }

    private Set<String> mine(Set<String> all) {
        Long family = se.ostberg.pluggis.student.StudentFamily.current();
        boolean owner = se.ostberg.pluggis.student.StudentFamily.currentIsOwner();
        Set<String> out = new java.util.LinkedHashSet<>();
        for (String d : all) {
            boolean known = students.byDeviceId(d).isPresent();
            if (known ? students.deviceInFamily(d, family) : owner) {
                out.add(d);
            }
        }
        return out;
    }
}
