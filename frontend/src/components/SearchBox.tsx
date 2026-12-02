import { useEffect, useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Alert, App, Button, Input, Spin } from "antd";
import type { InputRef } from "antd";
import { DeleteOutlined, HistoryOutlined, SearchOutlined } from "@ant-design/icons";
import { api } from "../api";
import "./SearchBox.css";

interface HistoryItem {
  id: number;
  query: string;
  mode: string;
  libraryId: number | null;
  libraryName: string | null;
  libraryIds?: number[];
  libraryNames?: string[];
  scopeUnavailable: boolean;
}

export default function SearchBox({ value, onChange, submit, replay, scope, disabled, loading }: {
  value: string;
  onChange: (value: string) => void;
  submit: (value: string) => void;
  replay: (value: string, mode: string, libraries: number[]) => void;
  scope: number[];
  disabled: boolean;
  loading: boolean;
}) {
  const { message, modal } = App.useApp();
  const cache = useQueryClient();
  const root = useRef<HTMLDivElement>(null);
  const input = useRef<InputRef>(null);
  const [open, setOpen] = useState(false);
  const [composing, setComposing] = useState(false);
  const [debounced, setDebounced] = useState("");
  const [removing, setRemoving] = useState(false);
  const query = value.trim();
  const popup = open && !disabled;
  useEffect(() => {
    if (composing) return;
    const timer = setTimeout(() => setDebounced(query), 350);
    return () => clearTimeout(timer);
  }, [query, composing]);
  useEffect(() => {
    function outside(event: Event) {
      if (event.target instanceof Node && !root.current?.contains(event.target)) setOpen(false);
    }
    document.addEventListener("pointerdown", outside);
    document.addEventListener("focusin", outside);
    return () => {
      document.removeEventListener("pointerdown", outside);
      document.removeEventListener("focusin", outside);
    };
  }, []);
  const history = useQuery({
    queryKey: ["personal-search-history"],
    queryFn: ({ signal }) => api<HistoryItem[]>("/search/history?includeSemantic=true", { signal }),
    enabled: popup && !query,
    retry: false,
    gcTime: 0,
    refetchOnWindowFocus: "always",
    refetchInterval: popup && !query ? 5000 : false,
  });
  const suggestions = useQuery({
    queryKey: ["search-suggestions", debounced, scope],
    queryFn: ({ signal }) => api<{ query: string }[]>(
      `/search/suggestions?q=${encodeURIComponent(debounced)}${scope.length === 1 ? `&libraryId=${scope[0]}` : scope.length > 1 ? `&libraryIds=${scope.join(",")}` : ""}`,
      { signal },
    ),
    enabled: popup && !composing && !!debounced && debounced === query && [...query].length <= 256,
    retry: false,
    gcTime: 0,
    refetchInterval: popup ? 5000 : false,
  });
  function search(text: string, mode?: string, libraries = scope) {
    if (composing || disabled) return;
    setOpen(false);
    if (mode) replay(text, mode, libraries);
    else submit(text);
  }
  async function remove(path: string) {
    if (removing) return;
    setRemoving(true);
    try {
      await api(path, { method: "DELETE" });
      await cache.invalidateQueries({ queryKey: ["personal-search-history"] });
    } catch (error) {
      message.error((error as Error).message);
    } finally {
      setRemoving(false);
    }
  }
  const suggestionPending = composing || debounced !== query || suggestions.isFetching;
  return (
    <div className="search-box" ref={root} onKeyDown={event => {
      if (composing || event.nativeEvent.isComposing) return;
      if (event.key === "Escape" && popup) {
        event.preventDefault();
        event.stopPropagation();
        input.current?.focus();
        setOpen(false);
      }
      if (["ArrowDown", "ArrowUp"].includes(event.key)) {
        event.preventDefault();
        setOpen(true);
        const choices = Array.from(root.current?.querySelectorAll<HTMLButtonElement>("[data-search-choice]:not(:disabled)") ?? []);
        if (!choices.length) return;
        const index = choices.indexOf(document.activeElement as HTMLButtonElement);
        const next = event.key === "ArrowDown" ? (index + 1) % choices.length : (index <= 0 ? choices.length - 1 : index - 1);
        choices[next].focus();
      }
    }}>
      <Input.Search
        ref={input}
        size="large"
        className="search-input"
        aria-label="搜索关键词"
        aria-haspopup="dialog"
        aria-expanded={popup}
        aria-controls={popup ? "search-assistance" : undefined}
        placeholder="输入文档标题或正文关键词"
        value={value}
        onFocus={() => setOpen(true)}
        onCompositionStart={() => setComposing(true)}
        onCompositionEnd={() => setComposing(false)}
        onChange={event => { onChange(event.target.value); setOpen(true); }}
        onSearch={(text, _event, info) => {
          if (info?.source === "clear") setOpen(true);
          else search(text);
        }}
        enterButton={<Button type="primary" aria-label="搜索">搜索</Button>}
        allowClear
        loading={loading}
      />
      {popup && (
        <div className="search-box-popup" id="search-assistance" role="dialog" aria-label={query ? "搜索匹配建议" : "最近搜索"}>
          <div className="search-box-heading">
            <strong>{query ? "匹配建议" : "最近搜索"}</strong>
            {!query && !history.isError && !!history.data?.length && (
              <Button type="text" size="small" disabled={removing} onClick={() => modal.confirm({
                title: "清空自己的全部搜索历史？",
                okText: "清空历史",
                cancelText: "取消",
                onOk: () => remove("/search/history"),
              })}>清空搜索历史</Button>
            )}
            <Button type="text" size="small" onClick={() => { input.current?.focus(); setOpen(false); }}>关闭</Button>
          </div>
          <div className="search-box-content">
            {!query ? (
              history.isError ? <Alert type="error" message="搜索历史加载失败" action={<Button size="small" onClick={() => void history.refetch()}>重试历史</Button>} />
              : history.isFetching ? <div className="search-box-status" role="status"><Spin size="small" />正在读取历史</div>
              : !history.data?.length ? <p className="search-box-status">还没有搜索历史</p>
              : <ul className="search-box-list">{history.data.map(item => (
                <li key={item.id}>
                  <button className="search-box-choice" type="button" data-search-choice disabled={item.scopeUnavailable}
                    aria-label={`再次搜索：${item.query}`} title={item.query}
                    onClick={() => search(item.query, item.mode, item.libraryIds ?? (item.libraryId === null ? [] : [item.libraryId]))}>
                    <HistoryOutlined aria-hidden />
                    <span><span className="search-box-title">{item.query}</span>
                      <small>{item.scopeUnavailable ? "原搜索范围已不可用" : item.libraryNames?.join("、") || item.libraryName || "全部可读知识库"}</small>
                    </span>
                  </button>
                  <Button type="text" size="small" icon={<DeleteOutlined aria-hidden />} disabled={removing}
                    aria-label={`删除搜索：${item.query}`} onClick={() => void remove(`/search/history/${item.id}`)} />
                </li>
              ))}</ul>
            ) : [...query].length > 256 ? <p className="search-box-status">搜索词最多 256 个字符</p>
              : suggestionPending ? <div className="search-box-status" role="status"><Spin size="small" />正在匹配资料</div>
              : suggestions.isError ? <Alert type="warning" message="匹配建议加载失败，可直接搜索" action={<Button size="small" onClick={() => void suggestions.refetch()}>重试建议</Button>} />
              : !suggestions.data?.length ? <p className="search-box-status">暂无标题匹配，按回车搜索正文</p>
              : <ul className="search-box-list">{suggestions.data.map(item => (
                <li key={item.query}>
                  <button type="button" className="search-box-choice" data-search-choice aria-label={`建议搜索：${item.query}`} title={item.query} onClick={() => search(item.query, "exact")}>
                    <SearchOutlined aria-hidden /><span className="search-box-title">{item.query}</span>
                  </button>
                </li>
              ))}</ul>}
          </div>
        </div>
      )}
    </div>
  );
}
