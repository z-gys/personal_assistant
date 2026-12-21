package ru.zgys.personalassistant.brief;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;

record BriefRequest(String owner, Instant at, Optional<Instant> plannedStart) {
    static BriefRequest manual(String owner, Instant now) {
        return new BriefRequest(owner, now, Optional.empty());
    }

    static BriefRequest morning(String owner, LocalDate date) {
        return new BriefRequest(owner, eight(date), Optional.of(eight(date.minusDays(1))));
    }

    private static Instant eight(LocalDate date) {
        return date.atTime(8, 0).atZone(Brief.MOSCOW).toInstant();
    }

    LocalDate date() {
        return LocalDate.ofInstant(at, Brief.MOSCOW);
    }

    boolean scheduled() {
        return plannedStart.isPresent();
    }
}
