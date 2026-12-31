import { host, mount, signal, Text } from "nsh";
import { TakuButton, TakuCard, TakuSegmented, TakuSurface } from "taku-ui";

interface Params {
  title?: string;
  choice?: string;
  state?: { choice?: string };
  options?: { id: string; label: string }[];
  confirm?: string;
}

function App() {
  const params = (host.params as Params | undefined) ?? {};
  const saved = params.state?.choice;
  const choice = signal<string>(saved && params.options?.some(item => item.id === saved) ? saved : params.choice ?? "");
  const error = signal<string>("");
  host.call("taku.ready", { state: { title: params.title ?? "", choice: choice() }, operations: [] });
  const choose = (id: string) => {
    choice.set(id);
    host.call("taku.state", { state: { title: params.title ?? "", choice: id }, operations: [] });
  };
  const confirm = () => {
    error.set("");
    host.call("taku.action", { actionId: "confirm", values: { choice: choice() } }).then(
      () => {},
      (reason: unknown) => error.set(reason instanceof Error ? reason.message : String(reason)),
    );
  };
  return (
    <TakuSurface>
      <TakuCard title={params.title}>
        <TakuSegmented items={params.options ?? []} value={choice()} onChange={choose} accessibilityLabel="Choice" />
        <TakuButton label={params.confirm ?? "Confirm"} onPress={confirm} />
        {error() ? <Text class="text-xs text-labels-destructive">{error()}</Text> : null}
      </TakuCard>
    </TakuSurface>
  );
}

mount(App);
