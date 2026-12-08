package com.Vaish.SpringSentinel.controller;

import com.Vaish.SpringSentinel.model.Role;
import com.Vaish.SpringSentinel.model.User;
import com.Vaish.SpringSentinel.repository.UserRepository;
import com.Vaish.SpringSentinel.security.JwtService;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.util.Map;

@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
@Tag(name = "1. Authentication")
public class AuthController {
    private final UserRepository userRepository;
    private final JwtService jwtService;
    private final PasswordEncoder passwordEncoder;

    // Legacy clients can still send premium flags. Only credentials are bound.
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Credentials(
            @NotBlank @Size(min = 3, max = 50) String username,
            @NotBlank String password) {
        public Credentials {
            if (password != null && password.getBytes(StandardCharsets.UTF_8).length > 72) {
                throw new IllegalArgumentException("Password exceeds BCrypt's 72-byte limit");
            }
        }
    }

    @Operation(summary = "Create a USER account")
    @PostMapping("/register")
    public ResponseEntity<Map<String, String>> register(@Valid @RequestBody Credentials input) {
        if ("admin".equalsIgnoreCase(input.username())
                || userRepository.findByUsername(input.username()).isPresent()) {
            throw duplicateUsername();
        }
        User user = new User();
        user.setUsername(input.username());
        user.setPassword(passwordEncoder.encode(input.password()));
        user.setRole(Role.USER);
        try {
            userRepository.saveAndFlush(user);
        } catch (DataIntegrityViolationException ex) {
            // The unique constraint also covers simultaneous signups.
            if (userRepository.findByUsername(input.username()).isPresent()) {
                throw duplicateUsername();
            }
            throw ex;
        }
        return authenticated(user, "User registered successfully");
    }

    @Operation(summary = "Login using username and password")
    @PostMapping("/login")
    public ResponseEntity<Map<String, String>> login(@Valid @RequestBody Credentials input) {
        User user = userRepository.findByUsername(input.username())
                .filter(found -> passwordEncoder.matches(input.password(), found.getPassword()))
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.UNAUTHORIZED, "Invalid credentials"));
        return authenticated(user, "Login successful");
    }

    private ResponseEntity<Map<String, String>> authenticated(User user, String message) {
        return ResponseEntity.ok(Map.of(
                "message", message,
                "token", jwtService.generateToken(user.getUsername()),
                "role", user.getRole().name()));
    }

    private ResponseStatusException duplicateUsername() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "Username already exists");
    }
}
