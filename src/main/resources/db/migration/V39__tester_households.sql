-- Households of Google Play's testers, ticked by hand in the admin dashboard, so measurements can leave them out.
-- Only for the admin: never sent to the app, changes no limit or behaviour.
ALTER TABLE household ADD COLUMN tester boolean NOT NULL DEFAULT false;
