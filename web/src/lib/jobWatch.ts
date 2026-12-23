/**
 * Jobs whose result the current page is waiting for and will show itself, so the global
 * notifier doesn't also announce them.
 *
 * The browser's other tabs can ask about them too. The server gives equal requests of one person
 * the same job, and a cancel ends it for everyone: the chart this tab has moved on from may be the
 * one another tab is waiting for, which then showed "The computation was cancelled" to someone
 * who cancelled nothing. So before a tab cancels a job it asks the others, and one that waits for
 * it says so.
 */
const watched = new Set<string>();

/** How long a tab waits for another to say it wants a job, in ms; 0 asks nobody. */
export const jobTabs = { waitMs: 250 };

type Message = { type: 'wanted?' | 'wanted'; id: string };

// undefined: not opened yet; null: this browser has no way to reach its other tabs.
let channel: BroadcastChannel | null | undefined;
const asking = new Map<string, Set<() => void>>();

function tabs(): BroadcastChannel | null {
  if (jobTabs.waitMs <= 0) return null;
  if (channel !== undefined) return channel;
  try {
    channel = typeof BroadcastChannel === 'function' ? new BroadcastChannel('dsp-jobs') : null;
  } catch {
    channel = null;
  }
  const opened = channel;
  opened?.addEventListener('message', (e: MessageEvent) => {
    const m = e.data as Partial<Message> | null;
    if (!m || typeof m.id !== 'string') return;
    if (m.type === 'wanted?') {
      if (watched.has(m.id)) opened.postMessage({ type: 'wanted', id: m.id } satisfies Message);
    } else if (m.type === 'wanted') {
      asking.get(m.id)?.forEach((answer) => answer());
    }
  });
  return channel;
}

export function watchJob(id: string): () => void {
  watched.add(id);
  // Listening from now on, to answer a tab that asks.
  tabs();
  return () => watched.delete(id);
}

export function isWatched(id: string): boolean {
  return watched.has(id);
}

/**
 * Whether another tab waits for the job: true as soon as one says so, false when none has after
 * {@link jobTabs}.waitMs, and false at once where the tabs can't be asked.
 */
export function wantedInAnotherTab(id: string): Promise<boolean> {
  const others = tabs();
  if (!others) return Promise.resolve(false);
  return new Promise((resolve) => {
    const waiting = asking.get(id) ?? new Set<() => void>();
    asking.set(id, waiting);
    const done = (wanted: boolean) => {
      clearTimeout(timer);
      waiting.delete(answer);
      if (!waiting.size) asking.delete(id);
      resolve(wanted);
    };
    const answer = () => done(true);
    const timer = setTimeout(() => done(false), jobTabs.waitMs);
    waiting.add(answer);
    try {
      others.postMessage({ type: 'wanted?', id } satisfies Message);
    } catch {
      done(false);
    }
  });
}

/** Closes the channel to the other tabs; the next job opens it again. */
export function closeJobTabs(): void {
  channel?.close();
  channel = undefined;
  asking.clear();
}
