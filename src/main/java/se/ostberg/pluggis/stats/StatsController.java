package se.ostberg.pluggis.stats;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/devices/{deviceId}/stats")
public class StatsController {

    private final StatsService stats;

    public StatsController(StatsService stats) {
        this.stats = stats;
    }

    /** Per läxa: antal besvarade frågor och andel rätt (övningar och testprov). */
    @GetMapping("/homework")
    public java.util.List<StatsService.HomeworkStats> perHomework(@PathVariable String deviceId) {
        return stats.perHomework(deviceId);
    }

    @GetMapping
    public StatsService.Stats stats(@PathVariable String deviceId, @RequestParam(defaultValue = "14") int days) {
        return stats.stats(deviceId, days);
    }
}
