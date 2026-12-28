package com.example.scheduler;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = {
        "scheduler.admin.username=test-admin",
        "scheduler.admin.password=test-password-123",
        "scheduler.encryption.key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
class SchedulerApplicationTests {

    @Test
    void contextLoads() {
    }

}
