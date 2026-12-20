# ClinicGrid conversational portal assistant

HMS_AI_PROVIDER=GROQ uses GROQ_API_KEY on the backend. FAQ remains the default. Set HMS_GROQ_SMOKE_TEST=true only for a deployment that should check a synthetic greeting at startup. Disable it after verification. Logs contain only status, never the key or body.

Greetings, identity, common patient portal tasks and clarifications go to Groq for natural-language replies. The model receives only server-authored instructions derived from a small topic vocabulary and language selection. It cannot see user messages, names, medical records or database results. Unrecognized questions get a clarification. This is not general-purpose medical chat.

Doctor search, opted-in recent appointment summaries, emergencies and medical refusals stay local. The assistant cannot perform bookings or cancellations. An unavailable provider falls back to local help.

The database has a constrained source column. Generated assistant messages are stored in the legacy FAQ_FALLBACK bucket with a reserved Groq AI prefix. The DTO decodes this into GROQ_LLM on send, replay and history. Earlier Groq-assisted guide messages retain their original badge. Use the DTO classification, not the raw legacy column, for reporting.
