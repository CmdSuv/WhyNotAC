import dev.whynotac.analysis.movement.MovementTracker;
import dev.whynotac.protocol.session.PlayerSession;
import dev.whynotac.protocol.session.SessionRegistry;
import dev.whynotac.protocol.session.TimelineEvent;
import dev.whynotac.protocol.session.TimelineListener;
import dev.whynotac.recording.read.RecordingReader;
import dev.whynotac.world.Replicas;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * The movement tracker's coverage over recordings, as the plugin runs it (the vanilla replicas, then the tracker): how
 * many ticks it EXPLAINED, made NO_CLAIM on or left UNTRACKED, and, for every tick not explained, why (the tick's
 * reason, numbers masked so equal causes add up). Where coverage is lost, and how much, is what decides which anchor or
 * model to work on next.
 *
 * <pre>java -cp WhyNotAC.jar MovementCoverage.java recording.wnrec...</pre>
 *
 * One JSON line per recording, then one for all of them together; then the commonest reasons, most ticks first.
 */
public final class MovementCoverage {

    private static final int TOP_REASONS = 30;

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            System.err.println("usage: MovementCoverage recording.wnrec...");
            System.exit(2);
        }
        Map<String, Long> total = new TreeMap<>();
        Map<String, Long> reasons = new HashMap<>();
        for (String file : args) {
            Map<String, Long> outcomes = new TreeMap<>();
            SessionRegistry registry = new SessionRegistry(Runnable::run, 1, (s, e, error) -> System.err.println(e + ": " + error));
            Replicas replicas = Replicas.vanilla();
            for (TimelineListener listener : replicas.listeners()) {
                registry.addListener(listener);
            }
            Map<PlayerSession, MovementTracker> trackers = new HashMap<>();
            registry.addListener((session, event) -> {
                MovementTracker tracker = trackers.computeIfAbsent(session, s -> new MovementTracker(s.pingLedger()));
                MovementTracker.Tick tick = tracker.onEvent(event, replicas.world().world(session), replicas.entities().entities(session),
                        replicas.inventory().inventory(session));
                if (tick == null) {
                    return;
                }
                outcomes.merge(tick.outcome().name(), 1L, Long::sum);
                if (tick.outcome() != MovementTracker.Outcome.EXPLAINED) {
                    String reason = tick.reason() == null ? "-" : tick.reason().replaceAll("-?[0-9]+(\\.[0-9]+)?(E-?[0-9]+)?", "#");
                    reasons.merge(tick.outcome().name() + " | " + (reason.length() > 160 ? reason.substring(0, 160) : reason), 1L, Long::sum);
                }
            });
            RecordingReader reader = RecordingReader.open(Path.of(file));
            PlayerSession session = registry.openReplay("coverage:" + Path.of(file).getFileName());
            TimelineEvent last = null;
            for (TimelineEvent event : reader) {
                session.deliver(event);
                last = event;
            }
            if (!session.isClosed() && last != null) {
                session.deliver(new TimelineEvent.Disconnected(last.sequence() + 1, last.nanoTime()));
            }
            System.out.println(json(Path.of(file).getFileName().toString(), outcomes));
            outcomes.forEach((outcome, ticks) -> total.merge(outcome, ticks, Long::sum));
        }
        System.out.println(json("all", total));
        reasons.entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
                .limit(TOP_REASONS)
                .forEach(e -> System.out.printf(Locale.ROOT, "%7d  %s%n", e.getValue(), e.getKey()));
    }

    private static String json(String name, Map<String, Long> outcomes) {
        long explained = outcomes.getOrDefault("EXPLAINED", 0L);
        long noClaim = outcomes.getOrDefault("NO_CLAIM", 0L);
        long untracked = outcomes.getOrDefault("UNTRACKED", 0L);
        long unexplained = outcomes.getOrDefault("UNEXPLAINED", 0L);
        long all = explained + noClaim + untracked + unexplained;
        return String.format(Locale.ROOT,
                "{\"recording\":\"%s\",\"ticks\":%d,\"explained\":%d,\"noClaim\":%d,\"untracked\":%d,\"unexplained\":%d,"
                        + "\"explainedOfAll\":%.4f,\"explainedOfClaimed\":%.4f}",
                name, all, explained, noClaim, untracked, unexplained,
                all == 0 ? 0.0 : (double) explained / all,
                explained + noClaim == 0 ? 0.0 : (double) explained / (explained + noClaim));
    }
}
