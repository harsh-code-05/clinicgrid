# ClinicGrid portal planner

This optional mode uses Groq to order approved portal instructions for multi-topic questions. It does not generate unrestricted responses, offer clinical advice, or change appointments. Examples include “video appointment kaise book karu?” and “find a doctor and book a slot”.

Set HMS_AI_PROVIDER=GROQ and GROQ_API_KEY in the backend environment only. FAQ remains the default. Roll back by restoring HMS_AI_PROVIDER=FAQ and redeploying. No migration or client secret is needed.

Only enum names like BOOK and VIDEO go to Groq. They can reveal a portal action. No chat content, identifier, specialty, appointment summary or history is in the request. Existing server-side chat storage still applies. Replies use locally maintained text. The persisted FAQ_FALLBACK source describes that local content. The Groq prefix identifies successful planning for the chat badge. Rate limits, invalid output, missing key or timeout use the local plan. Single-topic answers stay local. Other providers retain their existing data policies.

Directory lookup matches explicit specialty names and common -ologist aliases across all locations. It returns up to three directory entries, not time-slot availability. “And video” uses only the previous user turn in the same session. Opt-in summaries are recent records, not a guarantee of future appointments.

Before enabling, run the Maven test suite and frontend tests against the target branch, then use a synthetic patient account. Check multi-topic badge, blank key fallback, session isolation, emergency routing, opted-in and opted-out summaries, and doctor search. Confirm the model is accessible on the intended free account. Do not log request bodies or keys. The production frontend has separate doctor discovery changes; preserve them when integrating this patch.
