package com.squarely.auth.repo;

import com.squarely.auth.domain.User;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface UserRepository extends JpaRepository<User, Long> {
    Optional<User> findByEmail(String email);
    List<User> findByIdIn(List<Long> ids);
    List<User> findByUsernameIn(List<String> usernames);
}
