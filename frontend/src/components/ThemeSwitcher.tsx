import { useEffect, useState } from "react";
import { Button, Dropdown } from "antd";
import { DesktopOutlined, MoonOutlined, SunOutlined } from "@ant-design/icons";
import { useWorkspaceTheme, type ThemePreference } from "../theme";
import "./ThemeSwitcher.css";

const labels = { light: "浅色", dark: "深色", system: "跟随系统" };

export default function ThemeSwitcher({ className = "" }: { className?: string }) {
  const { preference, setPreference } = useWorkspaceTheme();
  const [open, setOpen] = useState(false);
  useEffect(() => {
    const close = () => setOpen(false);
    window.addEventListener("resize", close);
    return () => window.removeEventListener("resize", close);
  }, []);
  useEffect(() => setOpen(false), [preference]);
  const icon = preference === "light" ? <SunOutlined aria-hidden />
    : preference === "dark" ? <MoonOutlined aria-hidden /> : <DesktopOutlined aria-hidden />;

  return <Dropdown
    open={open}
    onOpenChange={setOpen}
    destroyOnHidden
    trigger={["click"]}
    placement="bottomRight"
    menu={{
      selectable: true,
      selectedKeys: [preference],
      items: [
        { key: "light", label: labels.light, icon: <SunOutlined aria-hidden /> },
        { key: "dark", label: labels.dark, icon: <MoonOutlined aria-hidden /> },
        { key: "system", label: labels.system, icon: <DesktopOutlined aria-hidden /> },
      ],
      onClick: ({ key }) => { setOpen(false); setPreference(key as ThemePreference); },
    }}
  >
    <Button className={`theme-switcher ${className}`} type="text" aria-label="切换外观" aria-haspopup="menu" aria-expanded={open} title={`外观：${labels[preference]}`} icon={icon} />
  </Dropdown>;
}
