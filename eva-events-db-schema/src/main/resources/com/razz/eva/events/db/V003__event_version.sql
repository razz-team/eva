-- The version of a versioned event, which a consumer needs to read it as its class. NULL for any other event.
-- "3 981966e0 70e19cbd" is version 3, and readers of version 2 or 3 understand it: first the number, then the pins of
-- the event's @Wire from the oldest version whose readers understand it up to its own.
--
-- It needs a lock on every partition, and while it waits for one, every insert of an event waits behind it. So it gives
-- up after 5 seconds, and is run again. lock_timeout would count for each partition anew.
SET LOCAL statement_timeout = '5s';

ALTER TABLE model_events ADD COLUMN event_version TEXT;
