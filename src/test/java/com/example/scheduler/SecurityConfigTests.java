package com.example.scheduler;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import java.util.UUID;

@SpringBootTest(properties = {
        "scheduler.admin.username=test-admin",
        "scheduler.admin.password=test-password-123",
        "scheduler.encryption.key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@AutoConfigureMockMvc
class SecurityConfigTests {
    @Autowired
    MockMvc mockMvc;

    @Test
    void requiresAuthenticationForPrivateEmployeeApis() throws Exception {
        mockMvc.perform(get("/login"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/workers"))
                .andExpect(status().is3xxRedirection());
        mockMvc.perform(get("/"))
                .andExpect(status().is3xxRedirection());
        mockMvc.perform(get("/api/workers").with(user("payroll-admin")))
                .andExpect(status().isOk());
    }

    @Test
    void requiresCsrfForStateChangingRequests() throws Exception {
        String hotelName = "CSRF test " + UUID.randomUUID();
        mockMvc.perform(post("/api/hotels")
                        .with(user("payroll-admin"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + hotelName + "\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/hotels")
                        .with(user("payroll-admin"))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + hotelName + "\"}"))
                .andExpect(status().isOk());
    }
}
