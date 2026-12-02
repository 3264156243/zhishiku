import { Select } from "antd";
import type { Library } from "../api";
import { hasPermission } from "../permissions";

export default function LibraryScopePicker({
  label,
  libraries,
  value,
  onChange,
}: {
  label: string;
  libraries: Library[];
  value: number[];
  onChange: (value: number[]) => void;
}) {
  return (
    <Select<number[]>
      aria-label={label}
      mode="multiple"
      allowClear
      showSearch
      optionFilterProp="label"
      placeholder="全部可读知识库"
      value={value}
      maxCount={100}
      maxTagCount="responsive"
      style={{ width: "100%" }}
      onChange={onChange}
      options={libraries
        .filter((library) => hasPermission(library, "READ"))
        .map((library) => ({
          value: library.id,
          label:
            library.name + (library.state === "ARCHIVED" ? "（只读）" : ""),
        }))}
    />
  );
}
