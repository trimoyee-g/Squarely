package com.squarely.expenses.ledger.api;

import com.squarely.common.security.AuthContext;
import com.squarely.expenses.group.service.GroupService;
import com.squarely.expenses.ledger.api.Dtos.*;
import com.squarely.expenses.ledger.service.BalanceService;
import com.squarely.expenses.ledger.service.LedgerService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
public class LedgerController {

    private final LedgerService ledger;
    private final BalanceService balances;
    private final GroupService groups;

    public LedgerController(LedgerService ledger, BalanceService balances, GroupService groups) {
        this.ledger = ledger;
        this.balances = balances;
        this.groups = groups;
    }

    // --- balances ---
    @GetMapping("/balances/me")
    public UserBalances myBalances() {
        return balances.forUser(AuthContext.userId());
    }

    @GetMapping("/balances/group/{groupId}")
    public GroupBalances groupBalances(@PathVariable long groupId) {
        groups.requireMember(groupId, AuthContext.userId());
        return balances.forGroup(groupId);
    }

    // --- personal debts ---
    @PostMapping("/personal-debts")
    @ResponseStatus(HttpStatus.CREATED)
    public LedgerEntryView createPersonalDebt(@Valid @RequestBody CreatePersonalDebtRequest req) {
        return ledger.createPersonalDebt(req, AuthContext.userId());
    }

    // --- ledger / audit ---
    @GetMapping("/ledger/group/{groupId}")
    public List<LedgerEntryView> groupLedger(@PathVariable long groupId) {
        groups.requireMember(groupId, AuthContext.userId());
        return ledger.forGroup(groupId);
    }

    @PostMapping("/ledger/{entryId}/reverse")
    @ResponseStatus(HttpStatus.CREATED)
    public LedgerEntryView reverse(@PathVariable long entryId) {
        return ledger.reverse(entryId, AuthContext.userId());
    }
}
