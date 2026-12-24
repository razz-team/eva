-- The version of a versioned event, which a consumer needs to read it as its class. NULL for any other event.
-- "3 981966e0 70e19cbd" is version 3, and readers of version 2 or 3 understand it: first the number, then the pins of
-- the event's @Wire from the oldest version whose readers understand it up to its own.
--
-- The lock is held for a moment only, but every insert of an event waits behind this statement while it waits for the
-- lock. So it gives up soon, and is run again.
SET LOCAL lock_timeout = '5s';

ALTER TABLE model_events ADD COLUMN event_version TEXT;
