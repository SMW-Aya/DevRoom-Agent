package dev.reviewroom;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@EnableScheduling
@SpringBootApplication
public class ReviewRoomApplication {
    public static void main(String[] args) {
        SpringApplication.run(ReviewRoomApplication.class, args);
    }
}
