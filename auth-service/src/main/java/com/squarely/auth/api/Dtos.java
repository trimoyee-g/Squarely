package com.squarely.auth.api;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.Locale;

/** Request/response payloads for the auth API. */
public final class Dtos {
        private Dtos() {
        }

        /**
         * Charset + length, plus a lookahead demanding at least one letter, so "123" and
         * "1.2._3" are out. Kept in sync with the CHECK constraint in V1__init.sql.
         */
        public static final String USERNAME_PATTERN = "^(?=.*[a-z])[a-z0-9._]{3,30}$";

        private static String normalize(String value) {
                return value == null ? null : value.trim().toLowerCase(Locale.ROOT);
        }

        public record SignupRequest(
                        @Email @NotBlank String email,
                        @NotBlank @Pattern(regexp = USERNAME_PATTERN, message = "3-30 characters from a-z 0-9 . _ , including at least one letter") String username,
                        @NotBlank @Size(min = 8, max = 100) String password,
                        @NotBlank String displayName) {
                public SignupRequest {
                        email = normalize(email);
                        username = normalize(username);
                        displayName = displayName == null ? null : displayName.trim();
                }
        }

        public record LoginRequest(
                        @Email @NotBlank String email,
                        @NotBlank String password) {
                public LoginRequest {
                        email = normalize(email);
                }
        }

        public record RefreshRequest(@NotBlank String refreshToken) {
        }

        public record RenameRequest(
                        @NotBlank @Pattern(regexp = USERNAME_PATTERN, message = "3-30 characters from a-z 0-9 . _ , including at least one letter") String username) {
                public RenameRequest {
                        username = normalize(username);
                }
        }

        public record TokenResponse(String accessToken, String refreshToken) {
        }

        public record UserView(long id, String email, String username, String displayName) {
        }
}
