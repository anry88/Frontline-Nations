# Current-state recovery for stale callbacks

Accepted 2026-12-03 for FNL-1.

Telegram query acknowledgement and the business context of a button have independent lifetimes. An expired acknowledgement alone does not prove that an owned battle-result navigation button is obsolete.

- Answer callback queries before game work. If the acknowledgement expired, permit only army navigation and post-battle primary-action navigation to revalidate ownership and read current state. Do not execute purchase, reward, contribution or battle confirmations on that path.
- If an application selection is stale and the current army needs restoration, show the current composition and price directly. Applying that plan still requires a fresh confirmation bound to group version, concrete units, composition and price.
- Preserve the existing transactional inventory, reservation, wallet and replay guards. No balance, starter-protection or battle-engine change is included.
- Record transport acknowledgement expiry separately from navigation errors. Retain only fixed callback-route and cause classifications, never raw callback payloads.

Regression coverage uses persisted recommendations, real inventory mutations and simulated Telegram HTTP responses, including expired acknowledgements, old onboarding/result buttons, stale plan versions/signatures, repeated confirmations and foreign battle ownership.
