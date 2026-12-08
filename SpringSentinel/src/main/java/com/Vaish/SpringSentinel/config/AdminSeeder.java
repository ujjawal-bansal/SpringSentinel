package com.Vaish.SpringSentinel.config;

import com.Vaish.SpringSentinel.model.Role;
import com.Vaish.SpringSentinel.model.User;
import com.Vaish.SpringSentinel.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.nio.charset.StandardCharsets;

@Configuration
@RequiredArgsConstructor
public class AdminSeeder {
    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;

    @Bean
    public CommandLineRunner seedAdmin(@Value("${ADMIN_PASSWORD}") String password) {
        if (password.isBlank() || password.length() < 12
                || password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new IllegalStateException("ADMIN_PASSWORD must be 12+ characters and at most 72 UTF-8 bytes");
        }
        return args -> {
            User admin = userRepository.findByUsername("admin").orElseGet(() -> {
                User user = new User();
                user.setUsername("admin");
                user.setRole(Role.ADMIN);
                user.setPremium(true);
                return user;
            });
            if (admin.getRole() != Role.ADMIN) {
                throw new IllegalStateException("Reserved admin account has an unexpected role");
            }
            // Rotate the legacy default password without logging either credential.
            if (admin.getPassword() == null || !passwordEncoder.matches(password, admin.getPassword())) {
                admin.setPassword(passwordEncoder.encode(password));
                userRepository.saveAndFlush(admin);
            }
        };
    }
}
