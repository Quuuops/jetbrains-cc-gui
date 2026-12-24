import { useEffect, useMemo, useRef, useState } from 'react';
import { sendBridgeEvent } from '../utils/bridge';
import type { EditTracking, SessionEditHistory, TrackingNotice } from '../utils/sessionEditHistory';

const RUNNING_AGENT_POLL_MS = 5000;
/** The CLI may still be flushing the transcript when a run ends. */
const SETTLE_DELAY_MS = 2000;

function readHistory(json: string): SessionEditHistory | null {
  try {
    const data = JSON.parse(json);
    if (typeof data?.sessionId !== 'string' || typeof data.requestId !== 'string') return null;
    return {
      ...data,
      success: data.success === true,
      roots: data.roots ?? [],
      problems: data.problems ?? [],
      records: data.records ?? [],
      excluded: data.excluded ?? [],
    };
  } catch {
    return null;
  }
}

/**
 * The edit history of the whole Claude session, read from disk so that it does not
 * depend on loaded pages, compaction or expanded agent cards.
 */
export function useSessionEditHistory(
  sessionId: string | null,
  provider: string,
  streaming: boolean,
  revision: number,
): EditTracking | undefined {
  const [response, setResponse] = useState<SessionEditHistory | null>(null);
  const [tick, setTick] = useState(0);
  const isClaude = provider === 'claude';
  const requestId = `${sessionId}:${revision}:${tick}`;
  const latestRequestId = useRef(requestId);

  useEffect(() => {
    const transfers = new Map<string, string[]>();
    window.onSessionEditsChunk = (transferId, chunk, isFinal) => {
      const chunks = transfers.get(transferId) ?? [];
      chunks.push(chunk);
      transfers.set(transferId, chunks);
      if (isFinal !== true && isFinal !== 'true') return;
      transfers.delete(transferId);
      const history = readHistory(chunks.join(''));
      // Responses can arrive out of order; an older one must not replace a newer one.
      if (history?.requestId === latestRequestId.current) setResponse(history);
    };
    return () => { delete window.onSessionEditsChunk; };
  }, []);

  useEffect(() => {
    if (!isClaude || !sessionId || streaming) return;
    latestRequestId.current = requestId;
    sendBridgeEvent('load_session_edits', JSON.stringify({ sessionId, requestId }));
  }, [isClaude, sessionId, streaming, requestId]);

  useEffect(() => {
    if (!isClaude || !sessionId || streaming) return;
    const timer = setTimeout(() => setTick(value => value + 1), SETTLE_DELAY_MS);
    return () => clearTimeout(timer);
  }, [isClaude, sessionId, streaming, revision]);

  const history = response?.sessionId === sessionId ? response : null;
  const loading = history?.requestId !== requestId;
  const agentsRunning = !loading && history?.problems.includes('running') === true;

  useEffect(() => {
    if (!agentsRunning || streaming) return;
    const timer = setTimeout(() => setTick(value => value + 1), RUNNING_AGENT_POLL_MS);
    return () => clearTimeout(timer);
  }, [agentsRunning, streaming]);

  return useMemo(() => {
    if (!isClaude) return undefined;
    const notices = new Set<TrackingNotice>(history?.problems);
    if (streaming) notices.add('running');
    else if (loading && sessionId) notices.add('loading');
    if (history && !history.success) notices.add('failed');
    const blockAll = loading || streaming || [...notices].some(notice => notice !== 'shell');
    if (history?.excluded.length) notices.add('excluded');
    return {
      history: history?.success ? history : null,
      notices: [...notices],
      blockAll,
      blockBatch: blockAll || notices.has('shell'),
    };
  }, [isClaude, sessionId, streaming, loading, history]);
}
