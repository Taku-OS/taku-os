import { Text, View } from "nsh";
import { TakuBadge, TakuTokens } from "taku-ui";

export function HeaderBanner(props: { title: string; badge: string }) {
  return (
    <View class="flex-row items-center justify-between gap-2">
      <Text style={{ fontSize: 20, fontWeight: "600", color: TakuTokens.colors.textPrimary }}>
        {props.title}
      </Text>
      <TakuBadge label={props.badge} tone="positive" />
    </View>
  );
}
