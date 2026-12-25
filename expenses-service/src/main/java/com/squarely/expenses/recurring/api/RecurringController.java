package com.squarely.expenses.recurring.api;

import com.squarely.common.security.AuthContext;
import com.squarely.expenses.ledger.api.Dtos.SettlementView;
import com.squarely.expenses.recurring.api.Dtos.*;
import com.squarely.expenses.recurring.service.RecurringService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;

@RestController
public class RecurringController {

    private final RecurringService service;

    public RecurringController(RecurringService service) {
        this.service = service;
    }

    @PostMapping("/recurring")
    @ResponseStatus(HttpStatus.CREATED)
    public RuleView create(@Valid @RequestBody CreateRecurringRuleRequest req) {
        return service.createRule(AuthContext.userId(), req);
    }

    @GetMapping("/recurring")
    public List<RuleView> myRules() {
        return service.rulesOf(AuthContext.userId());
    }

    @PatchMapping("/recurring/{id}")
    public RuleView update(@PathVariable long id, @Valid @RequestBody UpdateRecurringRuleRequest req) {
        return service.updateRule(id, AuthContext.userId(), req);
    }

    @DeleteMapping("/recurring/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable long id) {
        service.deactivateRule(id, AuthContext.userId());
    }

    @GetMapping("/obligations")
    public List<ObligationView> myObligations() {
        return service.obligationsOf(AuthContext.userId());
    }

    /** Safe to repeat: a bill gets one settlement, and later calls return it. */
    @PostMapping("/obligations/{id}/settle")
    public SettlementView settle(@PathVariable long id) {
        return service.settle(id, AuthContext.userId());
    }

    /** Manual tick for demo/testing; production runs it daily via {@code RecurringScheduler}. */
    @PostMapping("/recurring/run")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void run() {
        service.tick(LocalDate.now());
    }
}
