package com.nsure.ops;

import static org.assertj.core.api.Assertions.assertThat;

import com.nsure.common.BusinessTime;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** SLA working hours are the insurer's (Botswana time), not the server clock's zone. */
class BusinessHoursZoneTest {

    private static final ZoneId BOTSWANA = ZoneId.of("Africa/Gaborone");
    private static final Map<String, Object> CALENDAR = Map.of("workStartHour", 8, "workEndHour", 17,
            "workingDays", "MON,TUE,WED,THU,FRI", "holidays", "");

    @AfterEach
    void restore() {
        new BusinessTime("SYSTEM");
    }

    /** A Botswana wall-clock time as the server clock records it (whatever zone this JVM runs in). */
    private static LocalDateTime server(LocalDateTime botswana) {
        return botswana.atZone(BOTSWANA).withZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
    }

    @Test
    void dueTimesAreCountedInTheInsurersWorkingDay() {
        new BusinessTime("Africa/Gaborone");
        // Friday 15:00 Botswana + 4 working hours = Monday 10:00 Botswana, on any server clock.
        LocalDateTime due = OpsService.addWorkingHours(server(LocalDateTime.of(2026, 11, 13, 15, 0)), 4, CALENDAR);
        assertThat(due).isEqualTo(server(LocalDateTime.of(2026, 11, 16, 10, 0)));
        // Work opened at 16:30 Botswana on a Monday has half an hour that day.
        long minutes = OpsService.workingMinutesBetween(server(LocalDateTime.of(2026, 11, 16, 16, 30)),
                server(LocalDateTime.of(2026, 11, 17, 9, 0)), CALENDAR);
        assertThat(minutes).isEqualTo(90);
    }

    @Test
    void recordedTimesConvertBetweenTheServerClockAndBotswana() {
        new BusinessTime("Africa/Gaborone");
        LocalDateTime serverClock = ZonedDateTime.of(2026, 12, 6, 6, 37, 0, 0, ZoneId.of("UTC"))
                .withZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
        assertThat(BusinessTime.toLocal(serverClock)).isEqualTo(LocalDateTime.of(2026, 12, 6, 8, 37));
        assertThat(BusinessTime.toServer(LocalDateTime.of(2026, 12, 6, 8, 37))).isEqualTo(serverClock);
    }
}
