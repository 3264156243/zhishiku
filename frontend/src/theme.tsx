import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useLayoutEffect,
  useMemo,
  useState,
  type ReactNode,
} from "react";
import { ConfigProvider, theme as antTheme } from "antd";
import zhCN from "antd/locale/zh_CN";

export type ThemePreference = "system" | "light" | "dark";
type ThemeMode = Exclude<ThemePreference, "system">;
type WorkspaceTheme = {
  preference: ThemePreference;
  mode: ThemeMode;
  setPreference: (preference: ThemePreference) => void;
};

const storageKey = "zhixu.theme";
const systemQuery = "(prefers-color-scheme: dark)";
const ThemeContext = createContext<WorkspaceTheme | undefined>(undefined);

function parsePreference(value: string | null): ThemePreference {
  return value === "light" || value === "dark" ? value : "system";
}

function savedPreference(): ThemePreference {
  try {
    return parsePreference(localStorage.getItem(storageKey));
  } catch {
    return "system";
  }
}

function systemDark(): boolean {
  return window.matchMedia(systemQuery).matches;
}

function applyMode(mode: ThemeMode) {
  document.documentElement.dataset.theme = mode;
  document.documentElement.style.colorScheme = mode;
  document
    .querySelector('meta[name="theme-color"]')
    ?.setAttribute("content", mode === "dark" ? "#292b2c" : "#eeece7");
}

// Apply before the first React render so the initial canvas uses the chosen theme.
const initialPreference = savedPreference();
applyMode(initialPreference === "system" ? (systemDark() ? "dark" : "light") : initialPreference);

export function WorkspaceThemeProvider({ children }: { children: ReactNode }) {
  const [preference, updatePreference] = useState<ThemePreference>(savedPreference);
  const [darkSystem, setDarkSystem] = useState(systemDark);
  const mode: ThemeMode = preference === "system" ? (darkSystem ? "dark" : "light") : preference;

  useEffect(() => {
    const query = window.matchMedia(systemQuery);
    const update = () => setDarkSystem(query.matches);
    update();
    query.addEventListener("change", update);
    return () => query.removeEventListener("change", update);
  }, []);

  useEffect(() => {
    const sync = (event: StorageEvent) => {
      try {
        if (event.storageArea === localStorage && (event.key === storageKey || event.key === null)) {
          updatePreference(parsePreference(event.newValue));
        }
      } catch {
        // Storage can become inaccessible while the page remains open.
      }
    };
    window.addEventListener("storage", sync);
    return () => window.removeEventListener("storage", sync);
  }, []);

  useLayoutEffect(() => applyMode(mode), [mode]);

  const setPreference = useCallback((next: ThemePreference) => {
    const preference = parsePreference(next);
    updatePreference(preference);
    try {
      localStorage.setItem(storageKey, preference);
    } catch {
      // A blocked browser store still permits changing this window's theme.
    }
  }, []);

  const value = useMemo(() => ({ preference, mode, setPreference }), [preference, mode, setPreference]);
  const dark = mode === "dark";

  return (
    <ThemeContext.Provider value={value}>
      <ConfigProvider
        locale={zhCN}
        theme={{
          algorithm: dark ? antTheme.darkAlgorithm : antTheme.defaultAlgorithm,
          token: {
            colorPrimary: dark ? "#9eb3a3" : "#486959",
            colorPrimaryText: dark ? "#a2b7a6" : "#486959",
            colorPrimaryTextHover: dark ? "#bacabd" : "#3e5d4e",
            colorLink: dark ? "#a2b7a6" : "#486959",
            colorLinkHover: dark ? "#bacabd" : "#3e5d4e",
            colorLinkActive: dark ? "#a2b7a6" : "#486959",
            colorText: dark ? "#d1d2cd" : "#363936",
            colorTextSecondary: dark ? "#adb0a8" : "#62665f",
            colorTextTertiary: dark ? "#a5a9a2" : "#6a6e65",
            colorTextPlaceholder: dark ? "#a5a9a2" : "#6a6e65",
            colorBgLayout: dark ? "#292b2c" : "#eeece7",
            colorBgContainer: dark ? "#303234" : "#f7f5f0",
            colorBgElevated: dark ? "#353739" : "#f7f5f0",
            colorBorder: dark ? "#666c6d" : "#b7b3a9",
            colorBorderSecondary: dark ? "#44484a" : "#d8d5cd",
            colorFillAlter: dark ? "#353739" : "#f0eee8",
            controlItemBgActive: dark ? "#3b4740" : "#e1e7df",
            colorTextLightSolid: dark ? "#252e28" : "#f7f6f1",
            borderRadius: 8,
            fontFamily: '"Segoe UI", "Microsoft YaHei", sans-serif',
          },
          components: {
            Menu: {
              itemSelectedColor: dark ? "#a2b7a6" : "#486959",
              itemSelectedBg: dark ? "#3b4740" : "#e1e7df",
            },
            Tabs: { itemSelectedColor: dark ? "#a2b7a6" : "#486959" },
          },
        }}
      >
        {children}
      </ConfigProvider>
    </ThemeContext.Provider>
  );
}

export function useWorkspaceTheme(): WorkspaceTheme {
  const value = useContext(ThemeContext);
  if (!value) throw new Error("useWorkspaceTheme must be used inside WorkspaceThemeProvider");
  return value;
}
