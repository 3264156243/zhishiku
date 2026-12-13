import { useCallback, useEffect, useRef, useState } from "react";
import { useQueryClient } from "@tanstack/react-query";
import { api, ApiError, json } from "../api";
import type { Note } from "../api";

export function useNoteEditor() {
  const cache = useQueryClient();
  const [draft, setDraft] = useState<Note>();
  const [saved, setSaved] = useState<Note>();
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState("");
  const [conflict, setConflict] = useState(false);
  const [composing, setComposing] = useState(false);
  const composingRef = useRef(false);
  const currentRef = useRef<Note | undefined>(undefined);
  const savedRef = useRef<Note | undefined>(undefined);
  const requestRef = useRef<Promise<Note> | undefined>(undefined);

  const load = useCallback((note: Note) => {
    composingRef.current = false;
    setComposing(false);
    currentRef.current = note;
    savedRef.current = note;
    setDraft(note);
    setSaved(note);
    setError("");
    setConflict(false);
  }, []);

  const edit = (patch: Partial<Note>) => {
    const next = { ...currentRef.current!, ...patch };
    currentRef.current = next;
    setDraft(next);
    if (!conflict) setError("");
  };

  const persist = useCallback(async () => {
    if (requestRef.current) return requestRef.current;
    if (composingRef.current) return undefined;
    const current = currentRef.current;
    const previous = savedRef.current;
    if (!current || !previous) return undefined;
    if(current.restricted) throw new Error("来源受限，笔记暂不可编辑");
    if (
      current.title === previous.title &&
      current.content === previous.content
    )
      return previous;
    if (!current.title.trim()) {
      setError("请输入笔记标题，草稿内容已保留在当前编辑区");
      throw new Error("请输入笔记标题");
    }
    const submitted = { ...current, version: previous.version };
    setSaving(true);
    const request = api<Note>(`/notes/${current.id}`, json("PUT", submitted))
      .then(async (result) => {
        if (currentRef.current?.id === result.id) {
          savedRef.current = result;
          setSaved(result);
          const latest = result.masked ? result : { ...currentRef.current, version: result.version };
          currentRef.current = latest;
          setDraft(latest);
          setError("");
          setConflict(false);
        }
        await cache.invalidateQueries({ queryKey: ["notes"] });
        await cache.invalidateQueries({ queryKey: ["note-search"] });
        return result;
      })
      .catch((reason: Error) => {
        setError(reason.message);
        setConflict(reason instanceof ApiError && reason.status === 409);
        throw reason;
      })
      .finally(() => {
        requestRef.current = undefined;
        setSaving(false);
      });
    requestRef.current = request;
    return request;
  }, [cache]);

  const flush = async () => {
    if (composingRef.current) throw new Error("请先完成当前输入，再保存或切换笔记");
    if (conflict) throw new Error("服务器上已有新版本，请先处理版本冲突");
    if (requestRef.current) await requestRef.current;
    if (composingRef.current) throw new Error("请先完成当前输入，再保存或切换笔记");
    return persist();
  };

  const compositionChange = useCallback((value: boolean) => {
    composingRef.current = value;
    setComposing(value);
  }, []);

  const dirty =
    !!draft &&
    !draft.restricted &&
    !draft.masked &&
    !!saved &&
    (draft.title !== saved.title || draft.content !== saved.content);
  useEffect(() => {
    if (!dirty || saving || error || conflict || composing) return;
    const timer = window.setTimeout(() => {
      void persist().catch(() => {});
    }, 1500);
    return () => window.clearTimeout(timer);
  }, [dirty, draft?.title, draft?.content, saving, error, conflict, composing, persist]);

  const clear = () => { composingRef.current=false; setComposing(false); currentRef.current=undefined; savedRef.current=undefined; setDraft(undefined); setSaved(undefined); setError(""); setConflict(false); };
  return { draft, dirty, saving, error, conflict, composing, compositionChange, edit, load, flush, clear };
}
