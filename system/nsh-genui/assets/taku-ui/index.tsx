/**
 * taku-ui v1.0.0 — TakuOS foundation component library for NSH TSX projects.
 *
 * Built on `nsh` and `nsh/base` so native focus, keyboard handling, disabled states,
 * and TalkBack accessibility semantics stay intact while applying TakuOS design tokens.
 */
import { Text, View } from "nsh";
import { Button, Dialog, Input, Progress, Slider, Switch, Tab, Tabs } from "nsh/base";

export const TAKU_UI_VERSION = "1.0.0";

export const TakuTokens = {
  colors: {
    canvas: "#E3E3E3",
    surfaceDefault: "#FFFFFF",
    surfaceSecondary: "#F1F1F3",
    foreground: "#1B1B1B",
    textPrimary: "#1B1B1B",
    textSecondary: "#5C5C5E",
    textTertiary: "#828287",
    brand: "#FF5A1F",
    brandSoft: "#FF713E",
    positive: "#64CE74",
    destructive: "#CF343E",
    strokeHairline: "#D6D6D8",
    onInverse: "#FFFFFF",
  },
  radius: {
    sm: 8,
    md: 12,
    lg: 16,
    xl: 20,
    pill: 999,
  },
  spacing: {
    xs: 4,
    sm: 8,
    md: 12,
    lg: 16,
    xl: 20,
    xxl: 24,
  },
} as const;

export interface TakuSurfaceProps {
  children?: unknown;
  padding?: number;
  gap?: number;
  class?: string;
}

export function TakuSurface(props: TakuSurfaceProps) {
  return (
    <View
      class={props.class ?? "flex-1 bg-background"}
      style={{
        padding: props.padding ?? TakuTokens.spacing.lg,
        gap: props.gap ?? TakuTokens.spacing.md,
      }}
    >
      {props.children}
    </View>
  );
}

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

export function TakuCard(props: TakuCardProps) {
  return (
    <View
      class={props.class ?? "bg-card border border-border"}
      style={{
        borderRadius: TakuTokens.radius.lg,
        padding: props.padding ?? TakuTokens.spacing.lg,
        gap: props.gap ?? TakuTokens.spacing.sm,
      }}
    >
      {(props.title || props.subtitle || props.trailing) && (
        <View class="flex-row items-center justify-between gap-2">
          <View class="flex-1 gap-1">
            {props.title && (
              <Text style={{ fontSize: 16, fontWeight: "600", color: TakuTokens.colors.textPrimary }}>
                {props.title}
              </Text>
            )}
            {props.subtitle && (
              <Text style={{ fontSize: 13, color: TakuTokens.colors.textSecondary }}>
                {props.subtitle}
              </Text>
            )}
          </View>
          {props.trailing}
        </View>
      )}
      {props.children}
    </View>
  );
}

export type TakuButtonVariant = "primary" | "brand" | "secondary" | "ghost" | "destructive";

export interface TakuButtonProps {
  label: string;
  onPress?: () => void;
  variant?: TakuButtonVariant;
  disabled?: boolean;
  compact?: boolean;
  accessibilityLabel?: string;
}

export function TakuButton(props: TakuButtonProps) {
  const variant = props.variant ?? "primary";
  const bg =
    variant === "brand"
      ? TakuTokens.colors.brand
      : variant === "destructive"
        ? TakuTokens.colors.destructive
        : variant === "secondary"
          ? TakuTokens.colors.surfaceSecondary
          : variant === "ghost"
            ? "transparent"
            : TakuTokens.colors.foreground;
  const fg =
    variant === "secondary" || variant === "ghost"
      ? TakuTokens.colors.textPrimary
      : TakuTokens.colors.onInverse;
  const padV = props.compact ? 8 : 11;
  const padH = props.compact ? 12 : 16;

  return (
    <Button
      disabled={props.disabled}
      onPress={props.onPress}
      accessibilityLabel={props.accessibilityLabel ?? props.label}
      class="items-center justify-center active:opacity-70 disabled:opacity-40"
      style={{
        backgroundColor: bg,
        borderRadius: TakuTokens.radius.md,
        paddingVertical: padV,
        paddingHorizontal: padH,
      }}
    >
      <Text style={{ color: fg, fontSize: props.compact ? 13 : 14, fontWeight: "600" }}>
        {props.label}
      </Text>
    </Button>
  );
}

export interface TakuChipProps {
  label: string;
  selected?: boolean;
  disabled?: boolean;
  onPress?: () => void;
  accessibilityLabel?: string;
}

export function TakuChip(props: TakuChipProps) {
  const active = Boolean(props.selected);
  return (
    <Button
      disabled={props.disabled}
      onPress={props.onPress}
      accessibilityLabel={props.accessibilityLabel ?? props.label}
      class="items-center justify-center active:opacity-75 disabled:opacity-40"
      style={{
        backgroundColor: active ? TakuTokens.colors.foreground : TakuTokens.colors.surfaceSecondary,
        borderRadius: TakuTokens.radius.pill,
        paddingVertical: 6,
        paddingHorizontal: 12,
      }}
    >
      <Text
        style={{
          color: active ? TakuTokens.colors.onInverse : TakuTokens.colors.textPrimary,
          fontSize: 12,
          fontWeight: "500",
        }}
      >
        {props.label}
      </Text>
    </Button>
  );
}

export type TakuBadgeTone = "neutral" | "brand" | "positive" | "destructive";

export interface TakuBadgeProps {
  label: string;
  tone?: TakuBadgeTone;
}

export function TakuBadge(props: TakuBadgeProps) {
  const tone = props.tone ?? "neutral";
  const bg =
    tone === "brand"
      ? "#FFF0EA"
      : tone === "positive"
        ? "#E9F9EC"
        : tone === "destructive"
          ? "#FDECEF"
          : TakuTokens.colors.surfaceSecondary;
  const fg =
    tone === "brand"
      ? TakuTokens.colors.brand
      : tone === "positive"
        ? "#1D7F34"
        : tone === "destructive"
          ? TakuTokens.colors.destructive
          : TakuTokens.colors.textSecondary;
  return (
    <View
      style={{
        backgroundColor: bg,
        borderRadius: TakuTokens.radius.pill,
        paddingVertical: 3,
        paddingHorizontal: 9,
      }}
    >
      <Text style={{ color: fg, fontSize: 11, fontWeight: "600" }}>{props.label}</Text>
    </View>
  );
}

export interface TakuInputProps {
  value: string;
  onChange: (value: string) => void;
  onSubmit?: () => void;
  placeholder?: string;
  label?: string;
  disabled?: boolean;
}

export function TakuInput(props: TakuInputProps) {
  return (
    <View class="gap-1">
      {props.label && (
        <Text style={{ fontSize: 12, fontWeight: "500", color: TakuTokens.colors.textSecondary }}>
          {props.label}
        </Text>
      )}
      <Input
        value={props.value}
        disabled={props.disabled}
        onChange={({ value }: { value: string }) => props.onChange(value)}
        onSubmit={props.onSubmit}
        placeholder={props.placeholder}
        class="rounded-(--radius) border border-input bg-card px-3 py-2 text-foreground disabled:opacity-50"
      />
    </View>
  );
}

export interface TakuTabItem {
  id: string;
  label: string;
}

export interface TakuTabsProps {
  items: TakuTabItem[];
  value: string;
  onChange: (id: string) => void;
}

export function TakuTabs(props: TakuTabsProps) {
  return (
    <Tabs value={props.value} onChange={({ value }: { value: string }) => props.onChange(value)}>
      <View
        class="flex-row gap-1"
        style={{
          backgroundColor: TakuTokens.colors.surfaceSecondary,
          borderRadius: TakuTokens.radius.md,
          padding: 4,
        }}
      >
        {props.items.map((item) => {
          const active = item.id === props.value;
          return (
            <Tab
              value={item.id}
              class="flex-1 items-center justify-center"
              style={{
                backgroundColor: active ? TakuTokens.colors.surfaceDefault : "transparent",
                borderRadius: TakuTokens.radius.sm,
                paddingVertical: 7,
                paddingHorizontal: 10,
              }}
            >
              <Text
                style={{
                  fontSize: 13,
                  fontWeight: active ? "600" : "500",
                  color: active ? TakuTokens.colors.textPrimary : TakuTokens.colors.textSecondary,
                }}
              >
                {item.label}
              </Text>
            </Tab>
          );
        })}
      </View>
    </Tabs>
  );
}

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

export function TakuDialog(props: TakuDialogProps) {
  return (
    <Dialog open={props.open} onClose={props.onClose}>
      <View
        class="bg-card border border-border"
        style={{
          borderRadius: TakuTokens.radius.xl,
          padding: TakuTokens.spacing.xl,
          gap: TakuTokens.spacing.md,
        }}
      >
        <Text style={{ fontSize: 18, fontWeight: "600", color: TakuTokens.colors.textPrimary }}>
          {props.title}
        </Text>
        {props.body && (
          <Text style={{ fontSize: 14, color: TakuTokens.colors.textSecondary }}>
            {props.body}
          </Text>
        )}
        {props.children}
        <View class="flex-row justify-end gap-2">
          {props.onClose && (
            <TakuButton label={props.cancelLabel ?? "Cancel"} variant="secondary" compact onPress={props.onClose} />
          )}
          {props.onConfirm && (
            <TakuButton
              label={props.confirmLabel ?? "Confirm"}
              variant={props.destructive ? "destructive" : "primary"}
              compact
              onPress={props.onConfirm}
            />
          )}
        </View>
      </View>
    </Dialog>
  );
}

export function TakuSectionHeader(props: { title: string; detail?: string }) {
  return (
    <View class="flex-row items-baseline justify-between gap-2">
      <Text style={{ fontSize: 13, fontWeight: "600", color: TakuTokens.colors.textSecondary }}>
        {props.title}
      </Text>
      {props.detail && (
        <Text style={{ fontSize: 12, color: TakuTokens.colors.textTertiary }}>{props.detail}</Text>
      )}
    </View>
  );
}

export function TakuKeyValue(props: { label: string; value: string; accent?: boolean }) {
  return (
    <View class="flex-row items-center justify-between gap-3">
      <Text style={{ fontSize: 13, color: TakuTokens.colors.textSecondary }}>{props.label}</Text>
      <Text
        style={{
          fontSize: 14,
          fontWeight: "600",
          color: props.accent ? TakuTokens.colors.brand : TakuTokens.colors.textPrimary,
        }}
      >
        {props.value}
      </Text>
    </View>
  );
}

export function TakuDivider() {
  return <View style={{ height: 1, backgroundColor: TakuTokens.colors.strokeHairline }} />;
}

export function TakuEmptyState(props: { title: string; message?: string }) {
  return (
    <View class="items-center justify-center gap-1" style={{ paddingVertical: 24, paddingHorizontal: 16 }}>
      <Text style={{ fontSize: 15, fontWeight: "600", color: TakuTokens.colors.textPrimary }}>
        {props.title}
      </Text>
      {props.message && (
        <Text style={{ fontSize: 13, color: TakuTokens.colors.textSecondary }}>{props.message}</Text>
      )}
    </View>
  );
}

export { Switch as TakuSwitch, Slider as TakuSlider, Progress as TakuProgress };
