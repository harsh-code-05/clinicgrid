import { useCallback, useEffect, useRef, useState } from 'react';
import assistant, { mergeMessages, messageRequest } from '../api/aiAssistantService.js';
import { mutationErrorMessage } from '../api/responseValidation.js';
import './PatientAIAssistant.css';

const chatClock = new Intl.DateTimeFormat('en-IN', {
  timeZone: 'Asia/Kolkata', day: '2-digit', month: 'short', year: 'numeric',
  hour: '2-digit', minute: '2-digit', second: '2-digit', hour12: true,
});

function timestamp(value) {
  // Older ClinicGrid chat responses carry UTC wall time without an offset.
  const legacy = /^\d{4}-\d\d-\d\dT\d\d:\d\d(?::\d\d(?:\.\d+)?)?$/.test(value);
  const date = new Date(legacy ? value + 'Z' : value);
  return Number.isNaN(date.valueOf()) ? '' : chatClock.format(date) + ' IST';
}

function messageBody(message) {
  if (message.role !== 'ASSISTANT') return message.content;
  const body = message.content.replace(/^Groq(?: AI)? • ClinicGrid\n/, '');
  if (message.source !== 'DOCTOR_DIRECTORY') return body;
  const [specialty, ...lines] = body.split('\n');
  return <span className="assistant-directory">
    <strong>{specialty}</strong>
    {lines.filter(Boolean).map((line, index) => (
      <span key={index} className={/^\d{4}-\d{2}-\d{2}/.test(line) ? 'assistant-slots' : ''}>{line}</span>
    ))}
  </span>;
}

function renderSourceBadge(source) {
  if (source === 'EMERGENCY_ESCALATION') {
    return <span className="assistant-source-badge assistant-source-emergency" role="alert" title="Deterministic emergency escalation">Emergency Escalation</span>;
  }
  return null;
}

export default function PatientAIAssistant() {
  const [sessions, setSessions] = useState([]);
  const [selected, setSelected] = useState(null);
  const [messages, setMessages] = useState([]);
  const [draft, setDraft] = useState('');
  const [allowEducation, setAllowEducation] = useState(false);
  const [includeBills, setIncludeBills] = useState(false);
  const [includeAppointments, setIncludeAppointments] = useState(false);
  const [loadingSessions, setLoadingSessions] = useState(true);
  const [loadingMessages, setLoadingMessages] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [listError, setListError] = useState('');
  const [hasEarlier, setHasEarlier] = useState(false);
  const [page, setPage] = useState(0);
  const [hasMore, setHasMore] = useState(false);
  const [reload, setReload] = useState(0);
  const [historyFailed, setHistoryFailed] = useState(false);
  const operation = useRef(false);
  const pending = useRef(null);
  const active = useRef(null);
  const generation = useRef(0);
  const mounted = useRef(true);
  const bottom = useRef(null);

  const selectConversation = useCallback((id) => {
    active.current = id;
    generation.current++;
    pending.current = null;
    setIncludeAppointments(false);
    setIncludeBills(false);
    setAllowEducation(false);
    setSelected(id);
    setMessages([]);
    setDraft('');
    setError('');
    setHasEarlier(false);
    setHistoryFailed(false);
    setLoadingMessages(id !== null);
    setReload((value) => value + 1);
  }, []);

  useEffect(() => {
    mounted.current = true;
    const controller = new AbortController();
    assistant.sessions(0, controller.signal).then((data) => {
      if (!controller.signal.aborted) {
        setSessions(data);
        selectConversation(data[0]?.id ?? null);
        setHasMore(data.length === 30);
      }
    }).catch((cause) => {
      if (!controller.signal.aborted) {
        setListError(mutationErrorMessage(cause, 'Unable to load conversations. Refresh to retry.'));
      }
    }).finally(() => { if (!controller.signal.aborted) setLoadingSessions(false); });
    return () => { mounted.current = false; controller.abort(); };
  }, [selectConversation]);

  useEffect(() => {
    const controller = new AbortController();
    const request = generation.current;
    if (selected !== null) {
      assistant.messages(selected, undefined, controller.signal).then((data) => {
        if (!controller.signal.aborted && generation.current === request) {
          setMessages(data);
          setHasEarlier(data.length === 50);
        }
      }).catch((cause) => {
        if (!controller.signal.aborted && generation.current === request) {
          setHistoryFailed(true);
          setError(mutationErrorMessage(cause, 'Unable to load this conversation. Retry loading before sending.'));
        }
      }).finally(() => {
        if (!controller.signal.aborted && generation.current === request) setLoadingMessages(false);
      });
    }
    return () => { controller.abort(); };
  }, [selected, reload]);

  useEffect(() => {
    bottom.current?.scrollIntoView({ block: 'nearest', behavior: 'smooth' });
  }, [messages, busy]);

  async function newConversation() {
    if (operation.current) return;
    operation.current = true;
    setBusy(true);
    setListError('');
    try {
      const created = await assistant.create();
      if (mounted.current) {
        setSessions((current) => [created, ...current]);
        selectConversation(created.id);
      }
    } catch (cause) {
      if (mounted.current) setListError(mutationErrorMessage(cause, 'Unable to create a conversation.'));
    } finally {
      operation.current = false;
      if (mounted.current) setBusy(false);
    }
  }

  async function deleteConversation() {
    if (selected === null || operation.current || !window.confirm('Delete this conversation and its messages?')) return;
    operation.current = true;
    setBusy(true);
    setError('');
    const id = selected;
    try {
      await assistant.remove(id);
      if (mounted.current) {
        setSessions((current) => current.filter((session) => session.id !== id));
        selectConversation(null);
      }
    } catch (cause) {
      if (mounted.current) setError(mutationErrorMessage(cause, 'Unable to delete the conversation.'));
    } finally {
      operation.current = false;
      if (mounted.current) setBusy(false);
    }
  }

  async function send(event) {
    event.preventDefault();
    if (!draft.trim() || draft.length > 2000 || selected === null || operation.current || loadingMessages || historyFailed) return;
    operation.current = true;
    setBusy(true);
    setError('');
    const id = selected;
    try {
      const prev = pending.current;
      const retry = prev && prev.includeAppointments === includeAppointments
        && prev.includeBills === includeBills && prev.allowEducation === allowEducation;
      const baseReq = messageRequest(retry ? prev : null, draft);
      const request = { ...baseReq, includeAppointments, includeBills, allowEducation };
      pending.current = request;
      const turn = await assistant.send(id, request);
      if (mounted.current && active.current === id) {
        setMessages((current) => mergeMessages(current, turn));
        setDraft('');
        pending.current = null;
        setSessions((current) => {
          const session = current.find((item) => item.id === id);
          return session ? [{ ...session, updatedAt: turn[1].createdAt }, ...current.filter((item) => item.id !== id)] : current;
        });
      }
    } catch (cause) {
      if (mounted.current && active.current === id) {
        setError(mutationErrorMessage(cause, 'Unable to confirm delivery. Retry the same message to check its result.'));
      }
    } finally {
      operation.current = false;
      if (mounted.current) setBusy(false);
    }
  }

  async function loadEarlier() {
    if (operation.current || loadingMessages || !messages.length) return;
    operation.current = true;
    setLoadingMessages(true);
    setError('');
    const id = selected;
    const request = generation.current;
    try {
      const older = await assistant.messages(id, messages[0].id);
      if (mounted.current && request === generation.current) {
        setMessages((current) => mergeMessages(older, current));
        setHasEarlier(older.length === 50);
      }
    } catch (cause) {
      if (mounted.current && request === generation.current) setError(mutationErrorMessage(cause, 'Unable to load earlier messages.'));
    } finally {
      operation.current = false;
      if (mounted.current && request === generation.current) setLoadingMessages(false);
    }
  }

  async function loadMoreSessions() {
    if (operation.current) return;
    operation.current = true;
    setLoadingSessions(true);
    setListError('');
    try {
      const next = await assistant.sessions(page + 1);
      if (mounted.current) {
        setSessions((current) => [...new Map([...current, ...next].map((session) => [session.id, session])).values()]);
        setPage((current) => current + 1);
        setHasMore(next.length === 30);
      }
    } catch (cause) {
      if (mounted.current) setListError(mutationErrorMessage(cause, 'Unable to load more conversations.'));
    } finally {
      operation.current = false;
      if (mounted.current) setLoadingSessions(false);
    }
  }

  return (
    <section className="patient-assistant" aria-label="Patient AI Assistant">
      <aside className="assistant-sidebar" aria-label="Conversations">
        <button type="button" className="assistant-primary" disabled={busy || loadingSessions} onClick={newConversation}>New chat</button>
        {listError && <p role="alert" className="assistant-error">{listError}</p>}
        {loadingSessions && <p role="status">Loading conversations…</p>}
        {!loadingSessions && !listError && sessions.length === 0 && <p>No conversations yet.</p>}
        <ul>
          {sessions.map((session) => (
            <li key={session.id}>
              <button type="button" disabled={busy} aria-current={selected === session.id ? 'true' : undefined}
                onClick={() => { selectConversation(session.id); }}>
                <strong>{session.title}</strong>
                <time dateTime={session.updatedAt}>{timestamp(session.updatedAt)}</time>
              </button>
            </li>
          ))}
        </ul>
        {hasMore && <button type="button" disabled={busy || loadingSessions} onClick={loadMoreSessions}>Load more conversations</button>}
      </aside>
      <div className="assistant-conversation">
        <header>
          <div><h2>Patient AI Assistant</h2><p>Ask in English, Hindi or Hinglish. Groq may receive portal topics and specialty terms for search.</p></div>
          {selected !== null && <button type="button" disabled={busy} onClick={deleteConversation}>Delete chat</button>}
        </header>
        <div className="assistant-safety-banner" role="note">
          <strong>Medical Disclaimer:</strong> General education and portal help only. No diagnosis or prescriptions. In an emergency, immediately call local emergency services or visit the nearest ER.
        </div>
        <div className="assistant-messages" aria-label="Messages" aria-busy={loadingMessages || busy}>
          {hasEarlier && <button type="button" disabled={loadingMessages || busy} onClick={loadEarlier}>Load earlier messages</button>}
          {loadingMessages && <p role="status">Loading messages…</p>}
          {!loadingMessages && !historyFailed && messages.length === 0 && <div className="assistant-empty">
            <h3>{selected === null ? 'Start a conversation' : 'How can I help?'}</h3>
            {selected === null ? <p>Choose New chat to begin.</p> : <>
              <p>Choose a question to edit before sending.</p>
              <div className="assistant-suggestions">
                {['Find a cardiologist in Kanpur tomorrow', 'Video appointment kaise book karu?',
                  'मेरी अपॉइंटमेंट कब है?', 'Show my bills', 'Diabetes kya hai?'].map(question =>
                  <button type="button" key={question} disabled={busy} onClick={() => {
                    setDraft(question);
                    document.getElementById('assistant-message')?.focus();
                  }}>{question}</button>)}
              </div>
            </>}
          </div>}
          {messages.map((message) => (
            <article key={message.id} className={`assistant-message assistant-message-${message.role.toLowerCase()}`}>
              <div>
                <strong>{message.role === 'USER' ? 'You' : 'Assistant'}</strong>
                {message.role === 'ASSISTANT' && renderSourceBadge(message.source)}
              </div>
              <p>{messageBody(message)}</p>
              <time dateTime={message.createdAt}>{timestamp(message.createdAt)}</time>
            </article>
          ))}
          {busy && <p role="status" className="assistant-typing"><span aria-hidden="true">● ● ●</span> Working on your request…</p>}
          <div ref={bottom} />
        </div>
        {error && <p role="alert" className="assistant-error">{error}</p>}
        {historyFailed && <button type="button" disabled={busy || loadingMessages}
          onClick={() => { selectConversation(selected); }}>Retry loading conversation</button>}
        <form onSubmit={send} className="assistant-composer">
          <label htmlFor="assistant-message">Your message</label>
          <textarea id="assistant-message" value={draft} maxLength={2000}
            disabled={busy || selected === null || loadingMessages || historyFailed} placeholder="Ask about doctors, appointments or a health topic"
            onChange={(event) => { setDraft(event.target.value); }}
            onKeyDown={(event) => {
              if (event.key === 'Enter' && !event.shiftKey && !event.nativeEvent.isComposing) {
                event.preventDefault();
                event.currentTarget.form.requestSubmit();
              }
            }} />
          <div className="assistant-composer-actions">
            <div style={{ display: 'flex', flexDirection: 'column', gap: '4px' }}>
              <label className="assistant-opt-in-label">
                <input
                  type="checkbox"
                  checked={includeAppointments}
                  onChange={(e) => setIncludeAppointments(e.target.checked)}
                  disabled={busy || selected === null || loadingMessages}
                />
                <span>Include appointment summary when requested</span>
              </label>
              <label className="assistant-opt-in-label">
                <input type="checkbox" checked={includeBills} disabled={busy || selected === null || loadingMessages}
                  onChange={e => setIncludeBills(e.target.checked)} />
                Show my last three bills when requested
              </label>
              <label className="assistant-opt-in-label">
                <input type="checkbox" checked={allowEducation} disabled={busy || selected === null || loadingMessages}
                  onChange={e => setAllowEducation(e.target.checked)} />
                Allow Groq to receive filtered health questions and a recent topic for follow-ups
              </label>
              <small>Replies are saved in this chat. Up to 2,000 characters. Avoid personal details and medical records. Enter sends · Shift + Enter adds a line.</small>
            </div>
            <button className="assistant-primary" type="submit" disabled={busy || loadingMessages || historyFailed || selected === null || !draft.trim()}>Send</button>
          </div>
        </form>
      </div>
    </section>
  );
}
