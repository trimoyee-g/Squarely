package com.squarely.auth.domain;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;

@Entity
@Table(name = "users")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED) // JPA needs it; not for app code
public class User {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true)
    private String email;

    /** Unique handle, always lowercase. Normalized in Dtos.SignupRequest. */
    @Column(nullable = false, unique = true)
    private String username;

    @Column(name = "password_hash", nullable = false)
    private String passwordHash;

    @Column(name = "display_name", nullable = false)
    private String displayName;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    /** Equals createdAt until the first change, e.g. a username rename. */
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = createdAt;

    public User(String email, String username, String passwordHash, String displayName) {
        this.email = email;
        this.username = username;
        this.passwordHash = passwordHash;
        this.displayName = displayName;
    }

    public void rename(String username) {
        this.username = username;
    }

    /** Runs only when Hibernate issues an UPDATE, so a no-op rename leaves updatedAt alone. */
    @PreUpdate
    void touch() {
        updatedAt = Instant.now();
    }
}
