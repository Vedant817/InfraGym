package com.archforge.design.config;

import com.archforge.design.domain.UserEntity;
import com.archforge.design.repository.UserRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Creates the first reviewer account from the environment, once.
 *
 * This is the trusted path that is allowed to store ADMIN. Public registration always
 * stores USER and refuses the reserved administrator username, so reviewer access can
 * only come from configuration an operator controls.
 *
 * If the account already exists nothing is touched -- in particular its password is
 * not overwritten from a stale environment variable, and a pre-existing USER row is
 * not silently promoted. Promotion is an explicit database operation, not a side
 * effect of a restart.
 */
@Slf4j
@Component
public class AdminBootstrap implements ApplicationRunner {

    private final UserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final String username;
    private final String password;

    public AdminBootstrap(UserRepository users, PasswordEncoder passwordEncoder,
                          @Value("${archforge.auth.bootstrap-admin-user:}") String username,
                          @Value("${archforge.auth.bootstrap-admin-password:}") String password) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.username = username == null ? "" : username.trim();
        this.password = password == null ? "" : password;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        if (username.isEmpty() && password.isEmpty()) {
            return;
        }
        if (username.isEmpty() || password.length() < 10) {
            throw new IllegalStateException(
                    "archforge.auth.bootstrap-admin-user and a bootstrap-admin-password of at "
                            + "least 10 characters must be set together (or neither)");
        }
        String key = UserEntity.key(username);
        if (users.findByUsernameKey(key).isPresent()) {
            log.info("Bootstrap administrator '{}' already exists; leaving it unchanged", username);
            return;
        }
        try {
            users.saveAndFlush(UserEntity.create(username, username,
                    passwordEncoder.encode(password), UserEntity.ROLE_ADMIN));
            log.info("Created the bootstrap administrator '{}'", username);
        } catch (DataIntegrityViolationException e) {
            // Another instance bootstrapped at the same moment.
            log.info("Bootstrap administrator '{}' was created concurrently", username);
        }
    }
}
