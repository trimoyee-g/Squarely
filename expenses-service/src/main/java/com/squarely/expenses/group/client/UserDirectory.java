package com.squarely.expenses.group.client;

import com.squarely.expenses.group.client.AuthClient.UserView;
import feign.FeignException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

@Component
public class UserDirectory {

    private final AuthClient auth;

    public UserDirectory(AuthClient auth) {
        this.auth = auth;
    }

    public long idForUsername(String username) {
        return lookUp(username).stream()
                .filter(u -> u.username().equals(username))
                .map(UserView::id)
                .findFirst()
                .orElseThrow(
                        () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown username: " + username));
    }

    private List<UserView> lookUp(String username) {
        try {
            return auth.byUsernames(List.of(username));
        } catch (FeignException.Unauthorized e) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,
                    "Your session is no longer valid, please sign in again", e);
        } catch (FeignException.Forbidden e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "You are not allowed to look up users", e);
        } catch (FeignException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Could not look up the user, please try again", e);
        }
    }
}
