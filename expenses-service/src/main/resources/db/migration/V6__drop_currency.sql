-- Every amount is in INR, so there is no currency to store.
-- Stop if that isn't true of the existing rows: dropping the column would turn 10 USD into 10 INR.
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM expenses            WHERE currency <> 'INR')
    OR EXISTS (SELECT 1 FROM ledger_entries      WHERE currency <> 'INR')
    OR EXISTS (SELECT 1 FROM settlements         WHERE currency <> 'INR')
    OR EXISTS (SELECT 1 FROM recurring_rules     WHERE currency <> 'INR')
    OR EXISTS (SELECT 1 FROM payment_obligations WHERE currency <> 'INR') THEN
        RAISE EXCEPTION 'Found amounts that are not in INR. Convert or remove them before dropping currency.';
    END IF;
END $$;

ALTER TABLE expenses            DROP COLUMN currency;
ALTER TABLE ledger_entries      DROP COLUMN currency;
ALTER TABLE settlements         DROP COLUMN currency;
ALTER TABLE recurring_rules     DROP COLUMN currency;
ALTER TABLE payment_obligations DROP COLUMN currency;
