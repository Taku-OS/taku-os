export declare const TAKU_UI_VERSION: "1.0.0";

export declare const TakuTokens: {
  readonly colors: {
    readonly canvas: "#E3E3E3";
    readonly surfaceDefault: "#FFFFFF";
    readonly surfaceSecondary: "#F1F1F3";
    readonly foreground: "#1B1B1B";
    readonly textPrimary: "#1B1B1B";
    readonly textSecondary: "#5C5C5E";
    readonly textTertiary: "#828287";
    readonly brand: "#FF5A1F";
    readonly brandSoft: "#FF713E";
    readonly positive: "#64CE74";
    readonly destructive: "#CF343E";
    readonly strokeHairline: "#D6D6D8";
    readonly onInverse: "#FFFFFF";
  };
  readonly radius: {
    readonly sm: 8;
    readonly md: 12;
    readonly lg: 16;
    readonly xl: 20;
    readonly pill: 999;
  };
  readonly spacing: {
    readonly xs: 4;
    readonly sm: 8;
    readonly md: 12;
    readonly lg: 16;
    readonly xl: 20;
    readonly xxl: 24;
  };
};

export interface TakuSurfaceProps {
  children?: unknown;
  padding?: number;
  gap?: number;
  class?: string;
}
export declare function TakuSurface(props: TakuSurfaceProps): unknown;

export interface TakuCardProps {
  children?: unknown;
  title?: string;
  subtitle?: string;
  trailing?: unknown;
  padding?: number;
  gap?: number;
  elevated?: boolean;
  class?: string;
}
export declare function TakuCard(props: TakuCardProps): unknown;

export type TakuButtonVariant = "primary" | "brand" | "secondary" | "ghost" | "destructive";
export interface TakuButtonProps {
  label: string;
  onPress?: () => void;
  variant?: TakuButtonVariant;
  disabled?: boolean;
  compact?: boolean;
  accessibilityLabel?: string;
}
export declare function TakuButton(props: TakuButtonProps): unknown;

export interface TakuChipProps {
  label: string;
  selected?: boolean;
  disabled?: boolean;
  onPress?: () => void;
  accessibilityLabel?: string;
}
export declare function TakuChip(props: TakuChipProps): unknown;

export type TakuBadgeTone = "neutral" | "brand" | "positive" | "destructive";
export interface TakuBadgeProps {
  label: string;
  tone?: TakuBadgeTone;
}
export declare function TakuBadge(props: TakuBadgeProps): unknown;

export interface TakuInputProps {
  value: string;
  onChange: (value: string) => void;
  onSubmit?: () => void;
  placeholder?: string;
  label?: string;
  disabled?: boolean;
}
export declare function TakuInput(props: TakuInputProps): unknown;

export interface TakuTabItem {
  id: string;
  label: string;
}
export interface TakuTabsProps {
  items: TakuTabItem[];
  value: string;
  onChange: (id: string) => void;
}
export declare function TakuTabs(props: TakuTabsProps): unknown;

export interface TakuDialogProps {
  open: boolean;
  title: string;
  body?: string;
  confirmLabel?: string;
  cancelLabel?: string;
  destructive?: boolean;
  onConfirm?: () => void;
  onClose?: () => void;
  children?: unknown;
}
export declare function TakuDialog(props: TakuDialogProps): unknown;

export declare function TakuSectionHeader(props: { title: string; detail?: string }): unknown;
export declare function TakuKeyValue(props: { label: string; value: string; accent?: boolean }): unknown;
export declare function TakuDivider(): unknown;
export declare function TakuEmptyState(props: { title: string; message?: string }): unknown;
export { Switch as TakuSwitch, Slider as TakuSlider, Progress as TakuProgress } from "nsh/base";
