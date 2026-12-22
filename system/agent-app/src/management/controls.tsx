import {Children, createContext, Fragment, isValidElement, useCallback, useContext, useEffect, useRef, useState, type ReactElement, type ReactNode, type Ref} from 'react';
import {ActivityIndicator, Alert, TextInput, View, type TextInputProps} from 'react-native';
import {
  Button as TakuButton, Dialog, ListGroup, ListRow, TakuText, TextField, radius, size, space, textStyle, useTakuTheme,
} from '../design-system';
import {callAgent} from '../native/agent';
import {SecretField, type SecretFieldHandle} from '../native/SecretField';

/*
 * The management pages' building blocks (Settings › Developer › Codex plugins, MCP and Skills, and the
 * conversation tools the chat opens) on the design system, so they read like the rest of Settings.
 */

export function manage<T>(operation: string, params: Record<string, unknown> = {}) {
  return callAgent<T>('manageAssistant', {operation, ...params});
}

const errors: Record<string, string> = {
  INVALID_ARGUMENT: 'Check the values and try again.',
  INVALID_THREAD_ID: 'Open a conversation before using this control.',
  THREAD_UNAVAILABLE: 'This conversation is unavailable.',
  TASK_THREAD_MISMATCH: 'This task belongs to another conversation.',
  TASK_NOT_FOUND: 'This task no longer exists.',
  TASK_UNAVAILABLE: 'The task record could not be read.',
  INVALID_FILE_PATH: 'Use a visible path relative to the task workspace.',
  UNSUPPORTED_FILE_TYPE: 'Choose a supported text file.',
  FILE_NOT_FOUND: 'This file or folder is unavailable.',
  FILE_TOO_LARGE: 'This file exceeds the editor’s size limit.',
  FILES_UNAVAILABLE: 'The task workspace could not be accessed.',
  USER_UNAVAILABLE: 'Assistant management is unavailable for this Android user.',
  INVALID_CREDENTIAL: 'Enter a valid token.',
  SECRET_EMPTY: 'Enter a token.',
  REQUEST_EXPIRED: 'This request has ended. Refresh the pending requests.',
  REQUEST_RESPONSE_FAILED: 'The response was not confirmed. Refresh the pending requests.',
  REQUEST_UNAVAILABLE: 'This request cannot be shown.',
  SECURE_INPUT_REQUIRED: 'This request must be answered in Taku Agent.',
  RUNTIME_UNAVAILABLE: 'The native runtime could not complete this operation. Refresh before trying again.',
};

export function useOperation() {
  const pending = useRef(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const run = useCallback(async (action: () => Promise<void>) => {
    if (pending.current) return;
    pending.current = true;
    setBusy(true);
    setError('');
    try {
      await action();
    } catch (failure) {
      const message = failure instanceof Error ? failure.message : String(failure);
      setError(errors[message] ?? message);
    } finally {
      pending.current = false;
      setBusy(false);
    }
  }, []);
  return {busy, error, run, setError};
}

export function useManagementData<T>(load: () => Promise<T>) {
  const state = useOperation();
  const [data, setData] = useState<T>();
  const refresh = useCallback(async () => { setData(await load()); }, [load]);
  const {run} = state;
  useEffect(() => { void run(refresh); }, [run, refresh]);
  return {...state, data, setData, refresh};
}

type Confirmation = {title: string; description: string; execute: () => void; destructive: boolean};
let presentConfirmation: ((request: Confirmation) => void) | null = null;

/** Asks before something that cannot be undone, in the design-system Dialog of the page's [ConfirmHost]. */
export function confirm(title: string, description: string, execute: () => void, destructive = false) {
  if (presentConfirmation) { presentConfirmation({title, description, execute, destructive}); return; }
  Alert.alert(title, description, [{text: 'Cancel', style: 'cancel'}, {text: 'Confirm', style: destructive ? 'destructive' : 'default', onPress: execute}]);
}

/** Shows [confirm]'s questions; the management page mounts one. */
export function ConfirmHost() {
  const [request, setRequest] = useState<Confirmation | null>(null);
  useEffect(() => {
    presentConfirmation = setRequest;
    return () => { if (presentConfirmation === setRequest) presentConfirmation = null; };
  }, []);
  return <Dialog visible={request !== null} title={request?.title ?? ''} message={request?.description} confirmLabel="Confirm" cancelLabel="Cancel"
    destructive={request?.destructive} onCancel={() => setRequest(null)}
    onConfirm={() => { const asked = request; setRequest(null); asked?.execute(); }} />;
}

/** Inside a [Card], each piece is a row of the group: text and fields take a row's padding. */
const InCard = createContext(false);

/** A row's padding inside a card; nothing outside one. */
function Row({children}: {children: ReactNode}) {
  return useContext(InCard) ? <View style={{paddingVertical: space.standard, gap: space.small}}>{children}</View> : <>{children}</>;
}

export function Copy({children, muted = false}: {children: ReactNode; muted?: boolean}) {
  return <Row><TakuText selectable variant={muted ? 'caption/12-compact' : 'body/16-24'} color={muted ? 'secondary' : 'primary'}
    style={useContext(InCard) ? undefined : {paddingHorizontal: space.tight}}>{children}</TakuText></Row>;
}

/** Fragments open up, so every piece of a card is its own row with a divider. */
function rows(children: ReactNode): ReactElement[] {
  return Children.toArray(children).flatMap(child => !isValidElement(child) ? []
    : child.type === Fragment ? rows((child.props as {children?: ReactNode}).children) : [child]);
}

/** A Settings group: its title above a rounded card whose pieces are rows divided like Settings rows. */
export function Card({title, children}: {title?: string; children: ReactNode}) {
  return <InCard.Provider value><ListGroup title={title}>{rows(children)}</ListGroup></InCard.Provider>;
}

/** An action row (a destructive one in red); outside a card, a button. */
export function Button({label, onPress, disabled = false, destructive = false}: {label: string; onPress: () => void; disabled?: boolean; destructive?: boolean}) {
  if (useContext(InCard)) return <ListRow type={destructive ? 'destructive' : 'action'} label={label} disabled={disabled} onPress={onPress} />;
  return <TakuButton label={label} hierarchy={destructive ? 'destructive' : 'secondary'} fill disabled={disabled} onPress={onPress} style={{flexBasis: 'auto'}} />;
}

export function Field({label, multiline, editable, value, ...props}: TextInputProps & {label: string}) {
  const {colors} = useTakuTheme();
  if (!multiline) return <Row><TextField label={label} value={value} disabled={editable === false} autoCapitalize="none" {...props} /></Row>;
  return <Row><View style={{gap: space.small}}>
    <TakuText variant="caption/12-compact" color="secondary">{label}</TakuText>
    <TextInput accessibilityLabel={label} multiline autoCapitalize="none" editable={editable} value={value} placeholderTextColor={colors.labels.placeholder}
      style={[textStyle('body/16-24', false), {minHeight: 112, borderRadius: radius.cardsAndMenus, backgroundColor: colors.fills.controlBackground,
        color: colors.labels.primary, paddingHorizontal: space.standard, paddingVertical: space.regular, textAlignVertical: 'top'}]} {...props} />
  </View></Row>;
}

/** The pill of the design system around a native secret field (tokens and credentials never pass through JS). */
export function SecretBox({fieldRef, fieldId, placeholder, autoFocus, onSubmitEditing}: {
  fieldRef?: Ref<SecretFieldHandle>; fieldId?: string; placeholder: string; autoFocus?: boolean; onSubmitEditing?: () => void;
}) {
  const {colors} = useTakuTheme();
  return <Row><View style={{height: size.field.height, borderRadius: radius.full, backgroundColor: colors.fills.controlBackground,
    paddingHorizontal: space.standard, justifyContent: 'center'}}>
    <SecretField ref={fieldRef} fieldId={fieldId} placeholder={placeholder} textColor={colors.labels.primary} placeholderColor={colors.labels.placeholder}
      autoFocus={autoFocus} onSubmitEditing={onSubmitEditing} style={{flex: 1, height: size.field.height}} />
  </View></Row>;
}

export function Status({busy, error}: {busy: boolean; error: string}) {
  const {colors} = useTakuTheme();
  return <>{busy && <ActivityIndicator accessibilityLabel="Working" color={colors.labels.primary}/>}
    {error ? <TakuText selectable accessibilityLiveRegion="polite" variant="caption/12-compact" color="destructive"
      style={{paddingHorizontal: space.tight}}>{error}</TakuText> : null}</>;
}

export function Details({label, value}: {label: string; value: string | object | undefined}) {
  const [open, setOpen] = useState(false);
  if (value === undefined) return null;
  return <Row>
    <TakuButton label={open ? `Hide ${label}` : `View ${label}`} hierarchy="tertiary" size="compact" onPress={() => setOpen(!open)} />
    {open && <TakuText selectable variant="caption/12-compact" color="secondary">{typeof value === 'string' ? value : JSON.stringify(value, null, 2)}</TakuText>}
  </Row>;
}
