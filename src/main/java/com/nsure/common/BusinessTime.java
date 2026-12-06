package com.nsure.common;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.ZoneId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The insurer's business calendar day (NS-UX-003, P1.4): due dates, ages, event and effective dates, cut-offs and
 * "today" in every rule are dates in the insurer's time zone ({@code nsure.business.time-zone}, by default the
 * insurer's {@code nsure.insurer.timezone}), never the server's clock zone. Recorded-at timestamps stay on the server
 * clock, which production runs in UTC (storage in UTC). {@code SYSTEM} uses the server's own zone (tests).
 */
@Component
public class BusinessTime {

    private static volatile ZoneId zone = ZoneId.systemDefault();

    public BusinessTime(@Value("${nsure.business.time-zone:${nsure.insurer.timezone:SYSTEM}}") String configured) {
        zone = parse(configured);
    }

    /** Today in the insurer's time zone. */
    public static LocalDate today() {
        return LocalDate.now(zone);
    }

    /** The time now on the insurer's wall clock, for text a person reads (a document's "issued" stamp). */
    public static java.time.LocalDateTime nowLocal() {
        return java.time.LocalDateTime.now(zone);
    }

    /** A recorded-at time (server clock) as the insurer's wall-clock time, for text a person reads. */
    public static java.time.LocalDateTime toLocal(java.time.LocalDateTime serverClock) {
        return serverClock == null ? null
                : serverClock.atZone(ZoneId.systemDefault()).withZoneSameInstant(zone).toLocalDateTime();
    }

    /** An insurer wall-clock time back on the server clock (the zone recorded-at times are kept in). */
    public static java.time.LocalDateTime toServer(java.time.LocalDateTime local) {
        return local == null ? null : local.atZone(zone).withZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
    }

    /** The insurer's time zone. */
    public static ZoneId zone() {
        return zone;
    }

    static ZoneId parse(String configured) {
        if (configured == null || configured.isBlank() || "SYSTEM".equalsIgnoreCase(configured.trim())) {
            return ZoneId.systemDefault();
        }
        try {
            return ZoneId.of(configured.trim());
        } catch (DateTimeException ex) {
            throw new IllegalStateException("nsure.business.time-zone '" + configured + "' is not a time zone such as"
                    + " Africa/Gaborone.", ex);
        }
    }
}
