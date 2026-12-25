package com.squarely.expenses.group.api;

import com.squarely.expenses.group.domain.GroupMember.Role;
import com.squarely.expenses.group.split.SplitType;
import jakarta.validation.constraints.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;

public final class Dtos {
    private Dtos() {}

    public record CreateGroupRequest(@NotBlank String name) {}

    public record GroupView(long id, String name, long createdBy, int memberCount) {}

    public record AddMemberRequest(@NotBlank String username, Role role) {}

    public record MemberView(long userId, String username, Role role, Instant joinedAt) {}

    public record CreateExpenseRequest(
            @NotBlank String description,
            @NotBlank String category,
            @NotNull @Positive BigDecimal amount,
            @NotBlank @Size(min = 3, max = 3) String currency,
            @NotBlank String paidBy,
            @NotNull SplitType splitType,
            /** username -> value; meaning depends on splitType (see SplitCalculator). Must all be group members. */
            @NotEmpty Map<String, BigDecimal> participants) {}

    public record ExpenseView(
            long id, long groupId, String description, String category,
            BigDecimal amount, String currency, String paidBy,
            SplitType splitType, String createdBy, Instant createdAt,
            Map<String, BigDecimal> splits) {}
}
