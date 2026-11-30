package ru.personalassistant;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class PersonalAssistantApplication {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(PersonalAssistantApplication.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.run(args);
    }
}
