# Quiet hours

A person can set one daily period in which alerts wait. Migration 012 follows 001–011. The Android app sets it under Settings.

## Rules

- **Off by default.** Nothing waits until the person sets a period.
- **Alerts wait, they are not lost.** They use none of their five attempts, stay readable in the inbox at once, and arrive when the period ends.
- **Important sources can be allowed.** The person decides for each source, for example a smoke alarm. A sender cannot declare itself urgent.
- **Local time counts.** The period may cross midnight and follows the clock changes of the chosen time zone.
- **The start minute is quiet, the end minute is not.**
- **A period that begins late still counts.** An alert that was claimed but not yet sent is held back, and its attempt is returned. Content that was already handed over cannot be recalled.
- **Turning it off deletes the times,** because they show when someone sleeps.

If the server no longer knows a stored time zone, nothing is quiet. An alert at a bad time is better than one that never comes.

## REST API

Both calls need `notify.consents.manage`, and the same database login as consent. They share its call limit.

| Method | Route | Contract |
| --- | --- | --- |
| GET | /v1/quiet-hours | `enabled`, `start`, `end`, `timeZone` and `quietNow`. The three settings are null while quiet hours are off |
| PUT | /v1/quiet-hours | On: exactly `enabled` true, `start`, `end` and `timeZone`. Off: exactly `enabled` false. Returns the same fields as GET |
| PUT | /v1/delivery-consents | `duringQuietHours` true lets this source deliver in quiet hours. Without the field, the choice stays as it is |

- Times look like `22:00`. Start and end must differ.
- `timeZone` is a named place such as `America/Chicago`, in exactly this spelling, or `UTC`. Fixed offsets are refused, because they would be an hour wrong for half of the year.
- The choice for a source needs consent. Revoking the consent also removes the choice, and a new consent starts without it. Changing it does not move the start of the consent.
- The consent history also records this choice. Quiet hours themselves have no history.

## Upgrade and reversal

012 changes no event, consent or queued delivery. It recreates two consent functions with one more column at the end, so any EXECUTE permission that an operator granted on them beyond the recipient group must be granted again. The previous adapter keeps working after 012. Apply 012 before the matching adapter.

To reverse, stop the workers, restore the functions from 004, 006, 007 and 010, and drop the new functions, columns and table. No reversal has been tested.

## Limits

- One period for every day. No separate weekend, no "quiet for one hour", and no choice for each device.
- All alerts that waited arrive one after another when the period ends. They are not combined.
- Changing the time zone while traveling is up to the person or their app.
- Old copies of the database also hold the old quiet hours.

## Verification

`tests/postgres/quiet-hours.sh` uses fixed moments for midnight, half-hour zones and both clock changes, and real claims for waiting, allowed sources, late starts and refusals. The adapter tests run the worker and the web API over verified TLS. The server test sends an alert at "night" to a connected device through a real sign-in. The Android test sets quiet hours in the app, sees an alert wait, and lets its source through. No physical phone has been tested.
