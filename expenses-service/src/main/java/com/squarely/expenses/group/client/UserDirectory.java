package com.squarely.expenses.group.client;

import com.squarely.expenses.group.client.AuthClient.UserView;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

/**
 * Resolves usernames against auth-service. Used only at add-member /
 * group-create; expense
 * translation is local via the members table.
 */
@Component
public class UserDirectory {

    private final AuthClient auth;

    public UserDirectory(AuthClient auth) {
        this.auth = auth;
    }

    public long idForUsername(String username) {
        return auth.byUsernames(List.of(username)).stream()
                .filter(u -> u.username().equals(username))
                .map(UserView::id)
                .findFirst()
                .orElseThrow(
                        () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown username: " + username));
    }

    public String usernameForId(Long id) {
        return auth.byIds(List.of(id)).stream()
                .map(UserView::username)
                .findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown user ID: " + id));
    }
}
