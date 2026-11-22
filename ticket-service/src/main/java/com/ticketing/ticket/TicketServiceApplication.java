package com.ticketing.ticket;

import com.ticketing.ticket.config.ClientProperties;
import com.ticketing.ticket.config.HotnessProperties;
import com.ticketing.ticket.config.TicketCacheProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication(scanBasePackages = {"com.ticketing.ticket", "com.ticketing.common"})
@EnableConfigurationProperties({ ClientProperties.class, HotnessProperties.class, TicketCacheProperties.class })
@EnableScheduling
public class TicketServiceApplication {
    public static void main(String[] args) {
        SpringApplication.run(TicketServiceApplication.class, args);
    }
}
