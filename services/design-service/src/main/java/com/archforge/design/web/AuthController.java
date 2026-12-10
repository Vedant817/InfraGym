package com.archforge.design.web;

import com.archforge.design.service.AuthService;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Accounts and sessions.
 *
 * <p>Register and login are the only unauthenticated routes in the product, and they
 * carry no session state: the server issues a signed token and forgets the exchange.
 * Responses holding a token are {@code no-store} so no shared cache keeps one.
 */
@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private final AuthService auth;

    public AuthController(AuthService auth) {
        this.auth = auth;
    }

    @PostMapping("/register")
    public ResponseEntity<AuthDtos.SessionResponse> register(
            @RequestBody AuthDtos.RegisterRequest request) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(auth.register(request));
    }

    @PostMapping("/login")
    public ResponseEntity<AuthDtos.SessionResponse> login(
            @RequestBody AuthDtos.LoginRequest request) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(auth.login(request));
    }

    @PutMapping("/me")
    public AuthDtos.UserView updateProfile(Authentication authentication,
                                           @RequestBody AuthDtos.UpdateProfileRequest request) {
        return auth.updateProfile(authentication.getName(), request);
    }

    @GetMapping("/me")
    public AuthDtos.ProfileDetails me(Authentication authentication) {
        String role = authentication.getAuthorities().stream()
                .map(authority -> authority.getAuthority())
                .filter(authority -> authority.startsWith("ROLE_"))
                .map(authority -> authority.substring("ROLE_".length()))
                .findFirst().orElse("USER");
        return auth.profile(authentication.getName(), role);
    }
}
