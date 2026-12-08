package com.Vaish.SpringSentinel;

import com.Vaish.SpringSentinel.controller.AuthController;
import com.Vaish.SpringSentinel.model.Role;
import com.Vaish.SpringSentinel.model.User;
import com.Vaish.SpringSentinel.repository.UserRepository;
import com.Vaish.SpringSentinel.security.JwtService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AccountTests {
    private final UserRepository users = mock(UserRepository.class);
    private final JwtService jwt = mock(JwtService.class);
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();
    private final AuthController auth = new AuthController(users, jwt, encoder);

    @Test
    void ignoresInjectedIdentityRoleAndPremium() throws Exception {
        var input = new ObjectMapper().readValue("""
                {"username":"alice","password":"test123","id":1,"premium":true,"isPremium":true,"role":"ADMIN"}
                """, AuthController.Credentials.class);
        when(jwt.generateToken("alice")).thenReturn("jwt");
        auth.register(input);
        var saved = ArgumentCaptor.forClass(User.class);
        verify(users).saveAndFlush(saved.capture());
        User user = saved.getValue();
        assertThat(user.getId()).isNull();
        assertThat(user.isPremium()).isFalse();
        assertThat(user.getRole()).isEqualTo(Role.USER);
        assertThat(encoder.matches(input.password(), user.getPassword())).isTrue();
    }

    @Test
    void adminNameIsReservedEvenBeforeBootstrap() {
        assertThatThrownBy(() -> auth.register(new AuthController.Credentials("admin", "example")))
                .isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(users);
    }
}
