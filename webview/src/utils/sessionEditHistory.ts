import type { ToolResultBlock } from '../types';

/** One file-modifying tool call read from the session transcripts on disk. */
export interface SessionEditRecord {
  toolUseId: string;
  agentId: string;
  name: string;
  input?: Record<string, unknown>;
  result?: ToolResultBlock;
  /** Epoch millis of the call and of its result; the effect happened in between. */
  start?: number | null;
  end?: number | null;
  /** True when the conversation was rewound past this call. */
  rewound: boolean;
}

export type SessionEditProblem = 'damaged' | 'missing' | 'running' | 'shell' | 'unknown';

export interface SessionEditHistory {
  sessionId: string;
  requestId: string;
  success: boolean;
  roots: string[];
  problems: SessionEditProblem[];
  records: SessionEditRecord[];
  /** Calls the IDE withheld because their files are sensitive, outside the project or unidentifiable. */
  excluded: string[];
}

export type TrackingNotice = SessionEditProblem | 'loading' | 'failed' | 'excluded';

export interface EditTracking {
  history: SessionEditHistory | null;
  notices: TrackingNotice[];
  /** No file may be discarded. */
  blockAll: boolean;
  /** Files may only be discarded one by one. */
  blockBatch: boolean;
}

const SENSITIVE_PATH = new RegExp([
  String.raw`(^|/)\.(ssh|aws|gnupg|git)/`,
  String.raw`(^|/)\.(env(\..*)?|npmrc|netrc|pypirc)$`,
  String.raw`(^|/)\.?(credentials|secrets?)(\.(json|ya?ml|properties|xml|ini|toml|env))?$`,
  String.raw`(^|/)id_(rsa|dsa|ecdsa|ed25519)[^/]*$`,
  String.raw`\.(pem|key|p12|pfx|jks|keystore)$`,
].join('|'), 'i');

/** Comparable form of a path; relative paths resolve against `base`. */
export function canonicalPath(path: string, base = ''): string {
  const normalize = (value: string) => value.replace(/\\/g, '/').replace(/^\/mnt\/([a-z])\//i, '$1:/');
  let full = normalize(path);
  if (base && !/^([a-z]:)?\//i.test(full)) full = `${normalize(base)}/${full}`;
  const segments: string[] = [];
  for (const segment of full.split('/')) {
    if (segment === '..') segments.pop();
    else if (segment !== '.' && segment !== '') segments.push(segment);
  }
  const joined = `${full.startsWith('//') ? '//' : full.startsWith('/') ? '/' : ''}${segments.join('/')}`;
  // Windows drive and UNC paths are case-insensitive.
  return /^([a-z]:|\/\/)/i.test(joined) ? joined.toLowerCase() : joined;
}

/** Sensitive files and files outside the project are not tracked. Without roots only the former is known. */
export function isTrackablePath(filePath: string, roots: string[]): boolean {
  const path = canonicalPath(filePath, roots[0]);
  if (SENSITIVE_PATH.test(path)) return false;
  return roots.length === 0 || roots.some(root => path.startsWith(`${canonicalPath(root)}/`));
}

/** True when two agents' calls may have touched a file in either order. */
export function hasAmbiguousOrder(records: SessionEditRecord[]): boolean {
  return records.some((left, index) => records.slice(index + 1).some(right => {
    if (left.agentId === right.agentId) return false;
    if (left.start == null || left.end == null || right.start == null || right.end == null) return true;
    return left.start <= right.end && right.start <= left.end;
  }));
}

export function sortByEffectTime(records: SessionEditRecord[]): SessionEditRecord[] {
  const time = (record: SessionEditRecord) => record.end ?? record.start ?? Number.MAX_SAFE_INTEGER;
  return [...records].sort((left, right) => time(left) - time(right));
}
