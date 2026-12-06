package com.nsure;

import java.util.TimeZone;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class NsureApplication {

    public static void main(String[] args) {
        // The server clock is UTC on every machine, as in production: recorded-at times are stored in UTC
        // (hibernate.jdbc.time_zone), so times read through JPA and through plain JDBC agree. They are shown in the
        // insurer's time zone (Africa/Gaborone) by the screens and documents, never in the machine's own zone.
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        SpringApplication.run(NsureApplication.class, args);
    }
}
