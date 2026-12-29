type StorageTarget = "local" | "session" | Storage;

function resolveStorage(target: StorageTarget): Storage | null {
  if (typeof target !== "string") return target;
  if (typeof window === "undefined") return null;
  try {
    return target === "session" ? window.sessionStorage : window.localStorage;
  } catch {
    return null;
  }
}

export function readStorage(
  key: string,
  target: StorageTarget = "local",
  onError: string | null = null
): string | null {
  const storage = resolveStorage(target);
  if (!storage) return onError;
  try {
    return storage.getItem(key);
  } catch {
    return onError;
  }
}

export function writeStorage(
  key: string,
  value: string | null,
  target: StorageTarget = "local"
): void {
  const storage = resolveStorage(target);
  if (!storage) return;
  try {
    if (value === null) storage.removeItem(key);
    else storage.setItem(key, value);
  } catch {
    // Ignore quota exceeded / private-mode storage errors.
  }
}
