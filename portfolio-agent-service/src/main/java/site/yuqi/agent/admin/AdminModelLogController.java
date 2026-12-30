package site.yuqi.agent.admin;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import site.yuqi.agent.web.AuthenticatedPrincipal;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@RestController
@RequiredArgsConstructor
public class AdminModelLogController {
    private final ModelLogRepository repository;
    private final Optional<BigQueryModelLogs> warehouse;

    @GetMapping("/api/admin/model-logs")
    public ResponseEntity<?> list(HttpServletRequest request,
            @RequestParam(defaultValue = "recent") String source,
            @RequestParam(defaultValue = "24") int hours,
            @RequestParam(required = false) UUID runId,
            @RequestParam(defaultValue = "") String status,
            @RequestParam(defaultValue = "") String q,
            @RequestParam(required = false) Instant before,
            @RequestParam(required = false) UUID beforeId) {
        if (!AdminConversationController.isAdminCaller(AuthenticatedPrincipal.of(request))) {
            return error(403, "Admin access required.");
        }
        boolean remote = source.equals("bigquery");
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        if ((!remote && !source.equals("recent")) || !Set.of(24, 168, 720).contains(hours)
                || !Set.of("", "success", "failed", "cancelled").contains(status)
                || q.length() > 100 || (before == null) != (beforeId == null)
                || before != null && before.isAfter(now)) {
            return error(400, "Invalid model log filters.");
        }
        if (remote && warehouse.isEmpty()) return error(503, "BigQuery is not configured.");
        var filter = new ModelLog.Filter(now.minus(hours, ChronoUnit.HOURS), runId, status,
                q.strip().toLowerCase(Locale.ROOT), before == null ? now : before,
                beforeId == null ? new UUID(-1, -1) : beforeId);
        List<ModelLog> rows;
        try {
            rows = remote ? warehouse.orElseThrow().list(filter) : repository.list(filter);
        } catch (Exception ex) {
            return error(503, remote ? "BigQuery unavailable. Try Recent logs." : "Recent logs unavailable.");
        }
        int size = Math.min(rows.size(), ModelLog.Filter.PAGE_SIZE);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of(
                "source", source, "bigQueryEnabled", warehouse.isPresent(),
                "items", rows.subList(0, size), "hasMore", rows.size() > size));
    }

    private ResponseEntity<?> error(int code, String message) {
        return ResponseEntity.status(code).cacheControl(CacheControl.noStore()).body(Map.of("message", message));
    }
}
