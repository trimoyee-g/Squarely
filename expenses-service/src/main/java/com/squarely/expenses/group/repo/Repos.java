package com.squarely.expenses.group.repo;

import com.squarely.expenses.group.domain.Expense;
import com.squarely.expenses.group.domain.ExpenseGroup;
import com.squarely.expenses.group.domain.GroupMember;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/** Repositories for group-service, grouped in one file. */
public final class Repos {
    private Repos() {}

    public interface GroupRepository extends JpaRepository<ExpenseGroup, Long> {}

    public interface MemberRepository extends JpaRepository<GroupMember, Long> {
        List<GroupMember> findByGroupId(Long groupId);
        List<GroupMember> findByUserId(Long userId);
        Optional<GroupMember> findByGroupIdAndUserId(Long groupId, Long userId);
        Optional<GroupMember> findByGroupIdAndUsername(Long groupId, String username);
        boolean existsByGroupIdAndUserId(Long groupId, Long userId);

        /** Keep the denormalized username in step with auth-service (UserRenamed event). */
        @Modifying(clearAutomatically = true)
        @Query("update GroupMember m set m.username = :username where m.userId = :userId")
        int renameUser(@Param("userId") Long userId, @Param("username") String username);
    }

    public interface ExpenseRepository extends JpaRepository<Expense, Long> {
        List<Expense> findByGroupIdOrderByCreatedAtDesc(Long groupId);
    }
}
