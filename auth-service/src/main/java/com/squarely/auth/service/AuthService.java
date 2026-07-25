package com.squarely.auth.service;

import com.squarely.auth.api.Dtos.*;
import com.squarely.auth.domain.RefreshToken;
import com.squarely.auth.domain.User;
import com.squarely.auth.repo.RefreshTokenRepository;
import com.squarely.auth.repo.UserRepository;
import com.squarely.common.events.Events;
import com.squarely.common.events.Topics;
import com.squarely.common.security.JwtService;
import com.squarely.outbox.Outbox;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

@Service
public class AuthService {

    private static final int MAX_BATCH = 100;

    private final UserRepository userRepository;
    private final RefreshTokenRepository refreshTokens;
    private final PasswordEncoder encoder;
    private final JwtService jwt;
    private final LoginThrottle throttle;
    private final Outbox outbox;
    private final Duration refreshTtl;
    private final SecureRandom random = new SecureRandom();

    public AuthService(UserRepository userRepository, RefreshTokenRepository refreshTokens,
            PasswordEncoder encoder, JwtService jwt, LoginThrottle throttle, Outbox outbox,
            @Value("${security.jwt.refresh-ttl:P30D}") Duration refreshTtl) {
        this.userRepository = userRepository;
        this.refreshTokens = refreshTokens;
        this.encoder = encoder;
        this.jwt = jwt;
        this.throttle = throttle;
        this.outbox = outbox;
        this.refreshTtl = refreshTtl;
    }

    @Transactional
    public TokenResponse signup(SignupRequest req) {
        User user;
        try {
            user = userRepository.saveAndFlush(
                    new User(req.email(), req.username(), encoder.encode(req.password()), req.displayName()));
        } catch (DataIntegrityViolationException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Email or username already taken");
        }
        return issueTokens(user);
    }

    @Transactional
    public TokenResponse login(LoginRequest req) {
        // Before the BCrypt hash, not after: the throttle exists to stop us spending
        // CPU on
        // an attacker's guesses. Throws 429 while backing off, 503 if Redis is
        // unreachable.
        throttle.check(req.email());
        User user = userRepository.findByEmail(req.email())
                .filter(u -> encoder.matches(req.password(), u.getPasswordHash()))
                .orElseGet(() -> {
                    // Counts unknown emails too — otherwise "no such user" is a free oracle
                    // for enumerating which addresses are registered.
                    throttle.recordFailure(req.email());
                    return null;
                });
        if (user == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid credentials");
        }
        throttle.recordSuccess(req.email());
        return issueTokens(user);
    }

    @Transactional
    public TokenResponse refresh(String rawRefresh) {
        String hash = sha256(rawRefresh);
        RefreshToken token = refreshTokens.findByTokenHash(hash)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid refresh token"));
        if (token.getExpiresAt().isBefore(Instant.now()) && !token.isRevoked()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Expired refresh token");
        }

        if (refreshTokens.revokeIfActive(token.getId()) == 0) {
            refreshTokens.revokeAllForFamily(token.getFamilyId());
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Refresh token reuse detected");
        }
        User user = userRepository.findById(token.getUserId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "User gone"));
        return issueTokens(user, token.getFamilyId());
    }

    @Transactional
    public void logout(long userId) {
        refreshTokens.revokeAllForUser(userId);
    }

    @Transactional(readOnly = true)
    public UserView findUser(long userId) {
        return userRepository.findById(userId)
                .map(u -> new UserView(u.getId(), u.getEmail(), u.getUsername(), u.getDisplayName()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @Transactional(readOnly = true)
    public List<UserView> findUsers(List<Long> ids) {
        if (ids.size() > MAX_BATCH) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Too many ids (max " + MAX_BATCH + ")");
        }
        return userRepository.findByIdIn(ids).stream()
                // null email; name enumeration stays open, add group-scope if names become
                // sensitive. Username ships: it's the public handle, that's the whole point.
                .map(u -> new UserView(u.getId(), null, u.getUsername(), u.getDisplayName()))
                .toList();
    }

    @Transactional(readOnly = true)
    public List<UserView> findUsersByUsernames(List<String> usernames) {
        if (usernames.size() > MAX_BATCH) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Too many usernames (max " + MAX_BATCH + ")");
        }
        return userRepository.findByUsernameIn(usernames).stream()
                .map(u -> new UserView(u.getId(), null, u.getUsername(), u.getDisplayName()))
                .toList();
    }

    /** Change the caller's username and announce it so denormalized copies (e.g. group members) follow. */
    @Transactional
    public UserView rename(long userId, RenameRequest req) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (user.getUsername().equals(req.username())) {
            return new UserView(user.getId(), user.getEmail(), user.getUsername(), user.getDisplayName());
        }
        user.rename(req.username());
        try {
            userRepository.saveAndFlush(user);
        } catch (DataIntegrityViolationException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Username already taken");
        }
        outbox.append(Topics.USER_RENAMED, Long.toString(userId), new Events.UserRenamed(userId, req.username()));
        return new UserView(user.getId(), user.getEmail(), user.getUsername(), user.getDisplayName());
    }

    private TokenResponse issueTokens(User user) {
        return issueTokens(user, randomToken()); // fresh login starts a new family
    }

    private TokenResponse issueTokens(User user, String familyId) {
        String access = jwt.generateAccessToken(user.getId(), user.getEmail());
        String rawRefresh = randomToken();
        refreshTokens
                .save(new RefreshToken(user.getId(), familyId, sha256(rawRefresh), Instant.now().plus(refreshTtl)));
        return new TokenResponse(access, rawRefresh);
    }

    private String randomToken() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(digest);
        } catch (Exception e) {
            throw new IllegalStateException(e); // SHA-256 always present
        }
    }
}
