package com.archforge.design.repository;

import com.archforge.design.domain.UserEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

/** Registered accounts, looked up by their case-insensitive key. */
public interface UserRepository extends JpaRepository<UserEntity, UUID> {

    Optional<UserEntity> findByUsernameKey(String usernameKey);

    boolean existsByUsernameKey(String usernameKey);
}
