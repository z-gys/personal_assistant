package ru.zgys.personalassistant.brief;

import java.time.InstantSource;
import java.time.LocalDate;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ru.zgys.personalassistant.telegram.OwnerChatBinding;
import ru.zgys.personalassistant.telegram.TelegramApi;

@Component
public final class MorningBrief {
    private final InstantSource clock;
    private final OwnerChatBinding chat;
    private final TelegramApi api;
    private final BriefRunStore runs;
    private final BriefDelivery delivery;

    MorningBrief(InstantSource clock, OwnerChatBinding chat, TelegramApi api, BriefRunStore runs, BriefDelivery delivery) {
        this.clock = clock;
        this.chat = chat;
        this.api = api;
        this.runs = runs;
        this.delivery = delivery;
    }

    @Scheduled(cron = "0 0 8 * * *", zone = "Europe/Moscow", scheduler = "morningBriefScheduler")
    public void sendDue() {
        if (!chat.verified()) {
            return;
        }
        var now = clock.instant();
        var request = BriefRequest.morning(api.ownerId(), LocalDate.ofInstant(now, Brief.MOSCOW));
        if (!now.isBefore(request.at())) {
            send(request);
        }
    }

    @Scheduled(fixedDelayString = "PT1M", scheduler = "morningBriefRecoveryScheduler")
    public void recover() {
        if (!chat.verified()) {
            return;
        }
        var now = clock.instant();
        var today = BriefRequest.morning(api.ownerId(), LocalDate.ofInstant(now, Brief.MOSCOW));
        var dates = runs.pending(api.ownerId(), now);
        // A restart in the scheduled minute can miss the cron trigger itself.
        boolean live = now.isBefore(today.at().plusSeconds(60)) && dates.contains(today.date());
        if (live) {
            send(today);
        }
        for (var date : dates) {
            if (live && date.equals(today.date())) {
                continue;
            }
            try {
                if (!send(BriefRequest.morning(api.ownerId(), date)).get()) {
                    break;
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            } catch (ExecutionException ex) {
                throw new IllegalStateException("Не удалось восстановить утренний бриф.", ex.getCause());
            }
        }
    }

    private CompletableFuture<Boolean> send(BriefRequest request) {
        var claim = runs.claim(request);
        if (claim.isEmpty()) {
            return CompletableFuture.completedFuture(false);
        }
        var attempt = claim.get();
        var delivered = new CompletableFuture<Boolean>();
        try {
            PreparedBrief result;
            if (attempt.prepared().isPresent()) {
                result = attempt.prepared().get();
            } else {
                result = delivery.prepareMorning(attempt.request());
                runs.prepare(attempt, result);
            }
            delivery.sendMorning(attempt.request(), result, () -> delivered.complete(true),
                    () -> delivered.complete(false));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            delivered.complete(false);
        } catch (RuntimeException ex) {
            runs.finish(attempt, Optional.empty());
            throw ex;
        }
        return delivered.thenApply(success ->
                runs.finish(attempt, success ? Optional.of(clock.instant()) : Optional.empty()));
    }
}
