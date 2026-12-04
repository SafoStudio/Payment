package com.safostudio.mockpsp;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class MockProvidersApplication {
  public static void main(String[] args) {
    SpringApplication.run(MockProvidersApplication.class, args);
  }
}
