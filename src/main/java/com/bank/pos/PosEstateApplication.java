package com.bank.pos;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class PosEstateApplication {

    public static void main(String[] args) {
        SpringApplication.run(PosEstateApplication.class, args);
    }
}
