import { lazy, Suspense, useRef, useState } from "react";
import {
  App,
  Button,
  Input,
  Segmented,
  Select,
  Space,
  Spin,
  Tooltip,
} from "antd";
import type { TextAreaRef } from "antd/es/input/TextArea";
import {
  BoldOutlined,
  ItalicOutlined,
  FontSizeOutlined,
  UnorderedListOutlined,
  OrderedListOutlined,
  CheckSquareOutlined,
  BlockOutlined,
  CodeOutlined,
  LinkOutlined,
  TableOutlined,
} from "@ant-design/icons";
import {
  formatSelection,
  insertBlock,
  writingStructures,
  type FormatCommand,
  type TextEdit,
} from "./noteFormatting";
import "./NoteMarkdownEditor.css";

const MarkdownPreview = lazy(() => import("./MarkdownPreview"));
const commands = [
  { command: "bold", label: "加粗", icon: <BoldOutlined /> },
  { command: "italic", label: "斜体", icon: <ItalicOutlined /> },
  { command: "heading", label: "二级标题", icon: <FontSizeOutlined /> },
  { command: "bullet", label: "无序列表", icon: <UnorderedListOutlined /> },
  { command: "number", label: "有序列表", icon: <OrderedListOutlined /> },
  { command: "task", label: "待办列表", icon: <CheckSquareOutlined /> },
  { command: "quote", label: "引用段落", icon: <BlockOutlined /> },
  { command: "code", label: "代码块", icon: <CodeOutlined /> },
  { command: "link", label: "插入链接", icon: <LinkOutlined /> },
  { command: "table", label: "插入表格", icon: <TableOutlined /> },
] as const;

export function NoteMarkdownEditor({
  content,
  disabled,
  composing,
  onChange,
  onCompositionChange,
}: {
  content: string;
  disabled: boolean;
  composing: boolean;
  onChange: (content: string) => void;
  onCompositionChange: (value: boolean) => void;
}) {
  const { message } = App.useApp();
  const textarea = useRef<TextAreaRef>(null);
  const [mode, setMode] = useState<"edit" | "preview" | "split">("edit");
  const [structure, setStructure] = useState("meeting");
  function apply(edit: TextEdit) {
    if (disabled || composing) return;
    if (edit.content.length > 100000) {
      message.warning("正文已达到长度上限，请缩短内容后再插入");
      return;
    }
    onChange(edit.content);
    requestAnimationFrame(() => {
      const input = textarea.current?.resizableTextArea?.textArea;
      input?.focus();
      input?.setSelectionRange(edit.start, edit.end);
    });
  }
  function format(command: FormatCommand) {
    const input = textarea.current?.resizableTextArea?.textArea;
    apply(
      formatSelection(
        content,
        {
          start: input?.selectionStart ?? content.length,
          end: input?.selectionEnd ?? content.length,
        },
        command,
      ),
    );
  }
  return (
    <div className="note-markdown-editor">
      <div className="note-writing-controls">
        <Segmented
          aria-label="笔记编辑视图"
          value={mode}
          disabled={disabled || composing}
          options={[
            { value: "edit", label: "编辑" },
            { value: "preview", label: "预览" },
            { value: "split", label: "双栏" },
          ]}
          onChange={(value) => setMode(value as typeof mode)}
        />
        <Space wrap>
          <Select
            aria-label="写作结构"
            value={structure}
            disabled={disabled || composing || mode === "preview"}
            onChange={setStructure}
            options={writingStructures.map((value) => ({
              value: value.id,
              label: value.title,
            }))}
          />
          <Button
            disabled={disabled || composing || mode === "preview"}
            onClick={() => {
              const template = writingStructures.find(
                (value) => value.id === structure,
              )!;
              apply(
                insertBlock(
                  content,
                  { start: content.length, end: content.length },
                  template.content,
                ),
              );
            }}
          >
            追加写作结构
          </Button>
        </Space>
      </div>
      {mode !== "preview" && (
        <div
          className="note-format-toolbar"
          role="group"
          aria-label="笔记格式工具"
        >
          {commands.map((item) => (
            <Tooltip key={item.command} title={item.label}>
              <Button
                aria-label={item.label}
                icon={item.icon}
                disabled={disabled || composing}
                onMouseDown={(event) => event.preventDefault()}
                onClick={() => format(item.command)}
              />
            </Tooltip>
          ))}
        </div>
      )}
      <div className={`note-writing-surface note-writing-${mode}`}>
        {mode !== "preview" && (
          <Input.TextArea
            ref={textarea}
            aria-label="笔记正文"
            className="note-body"
            disabled={disabled}
            maxLength={100000}
            value={content}
            placeholder="写下你的思考，可使用Markdown排版"
            onCompositionStart={() => onCompositionChange(true)}
            onCompositionEnd={() => onCompositionChange(false)}
            onKeyDown={(event) => {
              if (
                !(event.ctrlKey || event.metaKey) ||
                event.altKey ||
                event.nativeEvent.isComposing ||
                composing
              )
                return;
              const shortcuts: Record<string, FormatCommand> = {
                b: "bold",
                i: "italic",
                k: "link",
              };
              const command = shortcuts[event.key.toLowerCase()];
              if (command) {
                event.preventDefault();
                format(command);
              }
            }}
            onChange={(event) => onChange(event.target.value)}
          />
        )}
        {mode !== "edit" && (
          <Suspense fallback={<Spin aria-label="正在加载排版预览" />}>
            <MarkdownPreview content={content} />
          </Suspense>
        )}
      </div>
      <div className="note-writing-status">
        <span>{composing ? "正在输入，完成后自动保存" : "Markdown格式"}</span>
        <span>{content.length.toLocaleString("zh-CN")} / 100,000</span>
      </div>
    </div>
  );
}
