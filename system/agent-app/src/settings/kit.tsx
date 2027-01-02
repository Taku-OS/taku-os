/**
 * The frame every Settings page shares (TAKU-581): one context with the gateway, page navigation
 * and toasts, the page scaffold (design-system Header over a scrolling column of groups) and the
 * overlays the pages use. All of it is built from `src/design-system`.
 *
 * Dialogs that take a secret are drawn inside the activity's own window (`InlineDialog`), not in a
 * `Modal`: a Modal is a separate window, which the screenshot protection of the activity
 * (`holdSecureScreen`) does not cover.
 */
import React, {createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, type ReactNode} from 'react';
import {BackHandler, KeyboardAvoidingView, Platform, Pressable, ScrollView, StyleSheet, View, useWindowDimensions, type NativeScrollEvent, type NativeSyntheticEvent, type ScrollViewProps} from 'react-native';
import {useSafeAreaInsets} from 'react-native-safe-area-context';
import {
  BottomSheet, Button, Header, ListGroup, ListRow, Scrim, SmoothSurface, TakuIcon, TakuText, Toast, blur, overColor, radius, size, space,
  useTakuTheme, type ToastTone,
} from '../design-system';
import {useKeyboardTop} from '../chat/useImeBottom';
import {EdgeBlur} from '../native/EdgeBlur';
import type {AgentAction} from '../native/agent';
import {holdSecureScreen} from '../native/agent';
import {newSecretFieldId, SavedKeyView, SecretField, type SecretFieldHandle} from '../native/SecretField';
import type {DeviceGateway} from '../native/deviceSettings';
import type {AppPermissionsRepository} from '../model/appPermissions';
import type {AccountText} from '../i18n/accounts';
import type {Language} from '../i18n';
import type {SettingsText, SettingsTextKey} from '../i18n/settings';
import {dialogSpace, pinsDialogActions, revealOffset, type RevealAlign} from './dialogLayout';
import {settingsScrollPosition, type SystemAiState} from './model';

export type PageName = 'home' | 'account' | 'runtime' | 'gemini' | 'agent' | 'model' | 'usage' | 'calls' | 'developer' | 'routing' | 'group' | 'bridge'
  | 'voice' | 'liveProvider' | 'voiceInput' | 'translation' | 'reading' | 'audioStatus' | 'keyboard' | 'appAccess' | 'appDetail' | 'workspaces' | 'workspace';
export type PageRef = {name: PageName; params?: Record<string, string>};
export type Gateway = <T = Record<string, unknown>>(action: AgentAction, params?: Record<string, unknown>) => Promise<T>;
export type ToastAction = {label: string; onPress: () => void};

export interface SettingsContextValue {
  language: Language;
  t: SettingsText;
  accountText: AccountText;
  call: Gateway;
  /** Taku Audio's and the keyboard's settings owners (Voice, Keyboard, their keys). */
  device: DeviceGateway;
  /** The App Permission Center (App access). */
  permissions: AppPermissionsRepository;
  push(page: PageRef): void;
  back(): void;
  /** Another screen of the app, such as `/workspaces`. */
  route(path: string): void;
  toast(message: string, tone?: ToastTone, action?: ToastAction): void;
  /** `readSystemAi`, shared by every page and read again while Settings is in front. */
  system: SystemAiState | null;
  systemFailed: boolean;
  loadingCredits: boolean;
  refreshSystem(): void;
  /** Shows what a write replied at once, over any older answer still on its way, and reads the rest again. */
  showSystem(written: Partial<SystemAiState>): void;
  /** True in the web catalog, where there is no gateway and no native credential field. */
  preview: boolean;
  /** The open page's place in the stack, and each place's last scroll offset: Back returns to where the parent was. */
  depth: number;
  scrollMemory: Map<number, number | 'end'>;
}

export const SettingsContext = createContext<SettingsContextValue | null>(null);

export function useSettings(): SettingsContextValue {
  const value = useContext(SettingsContext);
  if (!value) throw new Error('Settings pages render inside SettingsApp');
  return value;
}

const errorKeys: Record<string, SettingsTextKey> = {
  RUNTIME_DOWNLOAD_FAILED: 'rtInterrupted',
  RUNTIME_INVALID_MANIFEST: 'rtUnavailable',
  RUNTIME_DOWNLOAD_UNAVAILABLE: 'rtUnavailable',
  RUNTIME_STORAGE_ERROR: 'rtSpace',
  RUNTIME_INTEGRITY_FAILED: 'rtIntegrity',
  RUNTIME_DOWNLOAD_BUSY: 'rtBusy',
  RUNTIME_ACTIVE: 'rtActive',
  RUNTIME_COST_CHANGED: 'rtCostChanged',
  RUNTIME_ADDRESS_REFUSED: 'rtAddress',
  RUNTIME_UNAVAILABLE: 'rtOffline',
  RUNTIME_NOT_INSTALLED: 'runtimeNotInstalled',
  TASKS_RUNNING: 'tasksRunning',
  ASSISTANT_MODE_NOT_MAGPIE: 'switchAssistantFirst',
  INVALID_CONNECTION: 'invalidConnection',
  FEATURE_UNAVAILABLE: 'featureUnavailable',
  GROUP_IN_USE: 'groupInUse',
  INVALID_GROUP: 'errorGroup',
  INVALID_MEMBERS: 'errorMembers',
  GROUP_EXISTS: 'errorExists',
  GROUP_NOT_FOUND: 'errorMissing',
  INVALID_SCENE: 'errorScene',
  SCENE_NOT_FOUND: 'errorScene',
  MODEL_NOT_FOUND: 'errorModel',
  MODEL_UNAVAILABLE: 'errorModel',
  MAGPIE_UNAVAILABLE: 'errorGateway',
  JEV_DISABLED: 'jevDisabled',
  JEV_MODEL_REQUIRED: 'jevModelRequired',
  JEV_IMAGE_MODEL_REQUIRED: 'jevImageModelRequired',
  JEV_MODEL_UNAVAILABLE: 'jevModelUnavailable',
  JEV_TEST_FAILED: 'testJevFailed',
  KEY_NOT_SAVED: 'errorKeyNotSaved',
  SETTINGS_WRITE_FAILED: 'errorSettingsWrite',
  SETTINGS_CHANGED: 'errorSettingsChanged',
};

/** A failed gateway call, said for people. */
export function failureText(problem: unknown, t: SettingsText): string {
  const code = problem instanceof Error ? ((problem as {code?: string}).code || problem.message) : String(problem);
  const key = errorKeys[code] ?? errorKeys[problem instanceof Error ? problem.message : ''];
  return key ? t(key) : t('updateFailed');
}

/** Runs one operation at a time and reports a failure as an error toast. */
export function useOperation() {
  const {toast, t} = useSettings();
  const running = useRef(false);
  const [busy, setBusy] = useState(false);
  const mounted = useRef(true);
  useEffect(() => {
    mounted.current = true;
    return () => { mounted.current = false; };
  }, []);
  const run = useCallback(async (operation: () => Promise<void>, failure?: (problem: unknown) => string | null) => {
    if (running.current) return false;
    running.current = true;
    setBusy(true);
    try {
      await operation();
      return true;
    } catch (problem) {
      const message = failure ? failure(problem) : failureText(problem, t);
      if (message) toast(message, 'error');
      return false;
    } finally {
      running.current = false;
      if (mounted.current) setBusy(false);
    }
  }, [t, toast]);
  return {busy, run, mounted};
}

type Overlay = {present(node: ReactNode): void; dismiss(): void};
const OverlayContext = createContext<Overlay>({present: () => undefined, dismiss: () => undefined});

/** Shows a dialog over the current page (in the activity's window); [dismiss] closes it. */
export const useOverlay = () => useContext(OverlayContext);

/**
 * Holds the dialog shown over one page (in the activity's window). Back closes the dialog first.
 * SettingsApp puts one around each page, so the page and everything in it can present dialogs.
 */
export function OverlayHost({children}: {children: ReactNode}) {
  const [overlay, setOverlay] = useState<ReactNode>(null);
  const value = useMemo<Overlay>(() => ({present: setOverlay, dismiss: () => setOverlay(null)}), []);
  useEffect(() => {
    if (!overlay || Platform.OS === 'web') return;
    const subscription = BackHandler.addEventListener('hardwareBackPress', () => { setOverlay(null); return true; });
    return () => subscription.remove();
  }, [overlay]);
  return <OverlayContext.Provider value={value}>
    <View style={{flex: 1}}>
      {children}
      {overlay}
    </View>
  </OverlayContext.Provider>;
}

/**
 * A Settings page: the design-system Header with Back, then the page's groups 24 apart in a
 * column that scrolls and makes room for the keyboard.
 */
export function Page({title, children, footer}: {title: string; children: ReactNode; footer?: ReactNode}) {
  const {back, t, depth, scrollMemory, preview} = useSettings();
  const scroller = useRef<React.ComponentRef<typeof ScrollView>>(null);
  // Where this page was when a page opened over it; restored once its content is tall enough again.
  const [target] = useState(() => scrollMemory.get(depth) ?? 0);
  const restoring = useRef(target !== 0);
  // A fast fling can settle between two onScroll callbacks. Save its final offset as well.
  const saveScroll = ({nativeEvent: event}: NativeSyntheticEvent<NativeScrollEvent>) => {
    // Programmatic scrolls while skeletons are visible must not replace the user's target.
    if (restoring.current) return;
    scrollMemory.set(depth, settingsScrollPosition(event.contentOffset.y, event.contentSize.height, event.layoutMeasurement.height));
  };
  const restoreScroll = () => {
    if (!restoring.current) return;
    // Resolve the bottom against the native view after layout, including asynchronous rows.
    requestAnimationFrame(() => {
      if (!restoring.current) return;
      if (target === 'end') scroller.current?.scrollToEnd({animated: false});
      else scroller.current?.scrollTo({y: target, animated: false});
    });
  };
  return <PageFrame title={title} backLabel={t('back')} onBack={back} preview={preview} footer={footer} scroll={{
    ref: scroller, scrollEventThrottle: 16, onScroll: saveScroll, onScrollEndDrag: saveScroll, onMomentumScrollEnd: saveScroll,
    onScrollBeginDrag: () => { restoring.current = false; }, onLayout: restoreScroll, onContentSizeChange: restoreScroll,
  }}>{children}</PageFrame>;
}

/**
 * The frame of every Settings page, for screens outside Settings too (Proactivity): the content scrolls
 * under the title row, as on Plugins and Panels. Below the row it is sharp, and from there to the top of the
 * screen it blurs and fades progressively; the title and Back stay sharp above it. The page is clear over
 * the window's backdrop blur (`useChatBackdrop`); the web catalog ([preview]) has no window, so it keeps the canvas.
 */
export function PageFrame({title, backLabel, onBack, preview = false, footer, scroll, children}: {
  title: string; backLabel: string; onBack: () => void; preview?: boolean; footer?: ReactNode; children: ReactNode;
  scroll?: Omit<ScrollViewProps, 'children' | 'contentContainerStyle'> & {ref?: React.Ref<React.ComponentRef<typeof ScrollView>>};
}) {
  const {colors} = useTakuTheme();
  const insets = useSafeAreaInsets();
  const [headerHeight, setHeaderHeight] = useState<number>(size.header.height);
  const headerBottom = insets.top + headerHeight;
  return (
    <View style={{flex: 1, backgroundColor: preview ? colors.backgrounds.primary : 'transparent'}}>
      <KeyboardAvoidingView behavior={Platform.OS === 'ios' ? 'padding' : 'height'} style={{flex: 1}}>
        <EdgeBlur style={{flex: 1}} topSharp={headerBottom + space.small} topFull={0} sigma={blur.md} fade>
          <ScrollView keyboardShouldPersistTaps="handled" scrollIndicatorInsets={{top: headerBottom}} {...scroll}
            contentContainerStyle={{paddingHorizontal: space.standard, paddingTop: headerBottom + space.small,
              paddingBottom: insets.bottom + space.large, gap: space.section}}>
            {children}
            {footer}
          </ScrollView>
        </EdgeBlur>
      </KeyboardAvoidingView>
      <View pointerEvents="box-none" style={{position: 'absolute', top: 0, left: 0, right: 0, paddingTop: insets.top}}
        onLayout={event => setHeaderHeight(event.nativeEvent.layout.height - insets.top)}>
        <Header title={title} leading={{icon: 'chevronLeft', accessibilityLabel: backLabel, onPress: onBack}} />
      </View>
    </View>
  );
}

/** One line under a group or at the top of a page, in the secondary (or destructive) label color. */
export function Note({children, tone = 'secondary'}: {children: ReactNode; tone?: 'secondary' | 'tertiary' | 'destructive'}) {
  return <TakuText variant="caption/12-compact" color={tone} style={{paddingHorizontal: space.tight}}>{children}</TakuText>;
}

/** A group with a short explanation under its card. */
export function NotedGroup({title, note, children}: {title?: string; note?: string; children: ReactNode}) {
  return <View style={{gap: space.small}}>
    <ListGroup title={title}>{children}</ListGroup>
    {note ? <Note>{note}</Note> : null}
  </View>;
}

/** A card for forms (sign-in, editors): the group fill and radius with padding instead of rows. */
export function FormCard({title, children}: {title?: string; children: ReactNode}) {
  const {colors} = useTakuTheme();
  return <View style={{gap: space.standard}}>
    {title ? <TakuText variant="label/16" accessibilityRole="header">{title}</TakuText> : null}
    <SmoothSurface fill={colors.fills.tagBackground} radius={radius.cardsAndMenus} style={{padding: space.standard, gap: space.regular}}>
      {children}
    </SmoothSurface>
  </View>;
}

/** [next]: the choice opens a further step (such as a connection's models), so it opens even when already selected. */
export type SelectOption = {key: string; label: string; note?: string; selected: boolean; disabled?: boolean; next?: boolean; navigation?: boolean; download?: boolean; onSelect: () => void};

/** A choice that takes effect when tapped: a selection BottomSheet of select rows; it closes on a choice. */
export function SelectSheet({visible, title, note, options, empty, onClose}: {
  visible: boolean; title: string; note?: string; options: SelectOption[]; empty?: string; onClose: () => void;
}) {
  const {t} = useSettings();
  return <BottomSheet visible={visible} title={title} cancelLabel={t('cancel')} onCancel={onClose}>
    {note ? <View style={{paddingBottom: space.regular}}><TakuText variant="caption/12-compact" color="secondary" style={{textAlign: 'center'}}>{note}</TakuText></View> : null}
    {options.length ? <ListGroup>
      {options.map(option => <ListRow key={option.key} type={option.navigation ? 'nav' : 'select'} download={option.download}
        label={option.label} note={option.note} selected={option.selected}
        disabled={option.disabled} onPress={() => { onClose(); if (option.next || !option.selected) option.onSelect(); }} />)}
    </ListGroup> : <TakuText variant="body/16-24" color="tertiary" style={{textAlign: 'center', paddingVertical: space.standard}}>{empty}</TakuText>}
  </BottomSheet>;
}

type DialogView = React.ComponentRef<typeof View>;
/** Scrolls a field into view and keeps it there when the keyboard or the dialog's layout changes. */
const ShowDialogField = createContext<(field: DialogView | null, align: RevealAlign) => void>(() => undefined);
/** Shows the input of the surrounding [DialogField], for an input that sends no focus event. */
const ShowDialogInput = createContext<() => void>(() => undefined);

/** Why a dialog did not save. Every failed attempt makes a new one, even with the same message. */
export type DialogFailure = {message: string};

/**
 * A dialog's input with its label and error, scrolled into view together. Where they do not fit together, a new
 * [failure] shows the error, and focusing the input, or editing it so that the error goes, shows the input.
 */
export function DialogField({failure, autoFocus = false, children}: {failure?: DialogFailure | null; autoFocus?: boolean; children: ReactNode}) {
  const show = useContext(ShowDialogField);
  const field = useRef<DialogView>(null);
  const focused = useRef(false);
  const showInput = useCallback(() => show(field.current, 'start'), [show]);
  useEffect(() => { if (autoFocus) showInput(); }, [autoFocus, showInput]);
  useEffect(() => {
    if (failure) show(field.current, 'end');
    else if (focused.current) showInput();
  }, [failure, show, showInput]);
  return <View ref={field} style={{gap: space.small}}
    onFocus={() => { focused.current = true; showInput(); }} onBlur={() => { focused.current = false; }}>
    <ShowDialogInput.Provider value={showInput}>{children}</ShowDialogInput.Provider>
  </View>;
}

/**
 * A centered dialog drawn in the activity's window: the scrim, then the popup card with a title, an
 * optional message, content and two buttons. Inputs that take secrets use it (see the file comment).
 * The card fits between the status bar and the keyboard; its content scrolls between the title and the
 * buttons, or all of it does where that is too little room (`dialogLayout`).
 */
export function InlineDialog({title, message, children, confirmLabel, cancelLabel, onConfirm, onCancel, destructive = false, busy = false}: {
  title: string; message?: string; children?: ReactNode; confirmLabel: string; cancelLabel: string;
  onConfirm: () => void; onCancel: () => void; destructive?: boolean; busy?: boolean;
}) {
  const {colors} = useTakuTheme();
  const window = useWindowDimensions();
  const insets = useSafeAreaInsets();
  const keyboardTop = useKeyboardTop();
  const [hostHeight, setHostHeight] = useState(window.height);
  const [titleHeight, setTitleHeight] = useState(0);
  const [actionsHeight, setActionsHeight] = useState(0);
  const scroller = useRef<React.ComponentRef<typeof ScrollView>>(null);
  const shown = useRef<{field: DialogView | null; align: RevealAlign}>({field: null, align: 'start'});
  const offset = useRef(0);
  const viewport = useRef(0);
  const reveal = useCallback(() => {
    // After the native layout that made the field move.
    requestAnimationFrame(() => {
      const {field, align} = shown.current, content = scroller.current?.getInnerViewRef();
      // Before the first layout there is no viewport to scroll in; that layout reveals the field.
      if (!field || !content || !viewport.current) return;
      field.measureLayout(content, (_left, top, _width, height) => {
        // Scroll events lag behind the native offset, so an unchanged offset here does not mean it is in place.
        scroller.current?.scrollTo({animated: false,
          y: revealOffset({offset: offset.current, viewport: viewport.current, top, height, margin: space.small, align})});
      });
    });
  }, []);
  const show = useCallback((field: DialogView | null, align: RevealAlign) => { shown.current = {field, align}; reveal(); }, [reveal]);

  const minBody = 2 * size.field.height;
  const {maxHeight, ...padding} = dialogSpace({hostHeight, keyboardTop, insetTop: insets.top, insetBottom: insets.bottom,
    margin: space.standard, minHeight: minBody});
  const pinned = !!(message || children) && pinsDialogActions({maxHeight, title: titleHeight, actions: actionsHeight,
    frame: 4 * space.standard, minBody});
  // The title and buttons moving into the scrolled content move the field, even in a viewport of the same height.
  useEffect(reveal, [reveal, keyboardTop, pinned]);
  const heading = <View onLayout={event => setTitleHeight(event.nativeEvent.layout.height)}>
    <TakuText variant="label/16-tall" accessibilityRole="header" style={{textAlign: 'center'}}>{title}</TakuText>
  </View>;
  const actions = <View style={{flexDirection: 'row', gap: space.small, paddingTop: space.small}}
    onLayout={event => setActionsHeight(event.nativeEvent.layout.height)}>
    <Button label={cancelLabel} hierarchy="secondary" fill disabled={false} onPress={onCancel} />
    <Button label={confirmLabel} hierarchy={destructive ? 'destructive' : 'primary'} fill disabled={busy} onPress={onConfirm} />
  </View>;
  const inset = {paddingVertical: space.standard, gap: space.standard};
  return <View style={[StyleSheet.absoluteFill, {alignItems: 'center', justifyContent: 'center', paddingHorizontal: space.standard}, padding]}
    onLayout={event => setHostHeight(event.nativeEvent.layout.height)} accessibilityViewIsModal>
    <Scrim onPress={busy ? undefined : onCancel} />
    <SmoothSurface fill={overColor(colors.overlays.popupSurface, colors.fills.controlBackground)} radius={radius.sheets}
      style={[{width: Math.min(size.dialog.width, window.width - 2 * space.standard), maxHeight, paddingHorizontal: space.standard, overflow: 'hidden'},
        pinned && inset]}>
      {pinned ? heading : null}
      {/* Only the title and buttons move in and out: remounting the content would empty a credential field. */}
      <ScrollView ref={scroller} style={{flexGrow: 0, flexShrink: 1}} contentContainerStyle={pinned ? {gap: space.standard} : inset}
        keyboardShouldPersistTaps="handled" scrollEventThrottle={16}
        onScroll={event => { offset.current = event.nativeEvent.contentOffset.y; }}
        onLayout={event => {
          viewport.current = event.nativeEvent.layout.height;
          reveal();
        }}>
        {pinned ? null : heading}
        {message ? <TakuText variant="body/16-24" color="secondary">{message}</TakuText> : null}
        {children ? <ShowDialogField.Provider value={show}><View style={{gap: space.small}}>{children}</View></ShowDialogField.Provider> : null}
        {pinned ? null : actions}
      </ScrollView>
      {pinned ? actions : null}
    </SmoothSurface>
  </View>;
}

/** A confirmation before something that cannot be undone or that opens access. */
export function confirm(overlay: Overlay, t: SettingsText, options: {title: string; message?: string; confirmLabel: string; destructive?: boolean; onConfirm: () => void}) {
  overlay.present(<InlineDialog title={options.title} message={options.message} confirmLabel={options.confirmLabel} cancelLabel={t('cancel')}
    destructive={options.destructive} onCancel={overlay.dismiss} onConfirm={() => { overlay.dismiss(); options.onConfirm(); }} />);
}

/** How a saved key shows while hidden: dots only, never any of its characters. */
export const HIDDEN_KEY = '••••••••';

type SavedKeySource = {provider: 'fal' | 'gemini' | 'moss' | 'qwen' | 'local'; masked: string | null}
  | {provider: 'openrouter'; id: string; ref: string; masked: string};

/** Hiding the key unmounts the protected native view and clears its buffer. */
export function SavedKeyDialog({title, message, source, confirmLabel, onDelete}: {
  title: string; message?: string; source: SavedKeySource; confirmLabel: string; onDelete: () => void;
}) {
  const {t, toast, preview} = useSettings();
  const {colors} = useTakuTheme();
  const overlay = useOverlay();
  const [shown, setShown] = useState(false);
  useEffect(() => holdSecureScreen(), []);
  return <InlineDialog title={title} message={message} confirmLabel={confirmLabel} cancelLabel={t('cancel')} destructive
    onCancel={overlay.dismiss} onConfirm={() => { overlay.dismiss(); onDelete(); }}>
    <View style={{height: size.field.height, borderRadius: radius.full, backgroundColor: colors.fills.controlBackground,
      paddingHorizontal: space.standard, flexDirection: 'row', alignItems: 'center', gap: space.small}}>
      {shown && SavedKeyView && !preview ? <SavedKeyView style={{flex: 1, height: size.field.height}}
        source={JSON.stringify({op: 'displaySavedKey', ...source})} textColor={colors.labels.solid}
        onConceal={({nativeEvent}) => {
          setShown(false);
          if (nativeEvent.failed) toast(t('keyDisplayFailed'), 'error');
        }} /> : <TakuText variant="body/16-24" color="secondary" numberOfLines={1} style={{flex: 1}}
          accessibilityLabel={t('keyHidden')}>{HIDDEN_KEY}</TakuText>}
      {source.masked && SavedKeyView && !preview ? <Pressable onPress={() => setShown(value => !value)} hitSlop={16} accessibilityRole="button"
        accessibilityLabel={t(shown ? 'hideKey' : 'showKey')}>
        <TakuIcon name={shown ? 'eyeOn' : 'eyeOff'} size={size.field.icon} color={colors.icons.primary} />
      </Pressable> : null}
    </View>
  </InlineDialog>;
}

/** The pill input of the design system around the native credential field; in the web catalog a stand-in. */
export function SecretInput({fieldRef, fieldId, placeholder, revealed = false, autoFocus = false, onSubmitEditing}: {
  fieldRef: React.Ref<SecretFieldHandle>; fieldId?: string; placeholder: string; revealed?: boolean; autoFocus?: boolean; onSubmitEditing?: () => void;
}) {
  const {colors} = useTakuTheme();
  const {preview} = useSettings();
  const showInput = useContext(ShowDialogInput);
  // The native field sends no focus event to JavaScript; the tap that focuses it stands in.
  return <View onTouchEnd={showInput} style={{height: size.field.height, borderRadius: radius.full, backgroundColor: colors.fills.controlBackground,
    paddingHorizontal: space.standard, justifyContent: 'center'}}>
    {preview ? <TakuText variant="body/16-24" color="placeholder">{placeholder}</TakuText>
      : <SecretField ref={fieldRef} fieldId={fieldId} placeholder={placeholder} textColor={colors.labels.primary} placeholderColor={colors.labels.placeholder}
        revealed={revealed} autoFocus={autoFocus} onSubmitEditing={onSubmitEditing} style={{flex: 1, height: size.field.height}} />}
  </View>;
}

/**
 * A dialog that sends one secret straight from the native field to the gateway. It keeps the
 * window out of screenshots while open, stays open on an error (shown under the field) and
 * closes once [onSubmit] resolves, then calls [onSaved] (which may present the next dialog).
 */
export function SecretDialog({title, message, placeholder, confirmLabel, revealed = false, children, footer, onSubmit, onSaved, errorText}: {
  title: string; message?: string; placeholder: string; confirmLabel: string; revealed?: boolean; children?: ReactNode;
  /** Under the field, such as Delete for a saved key. */
  footer?: ReactNode;
  /** [fieldId] identifies the native field for calls that are not gateway calls (Taku Audio keys). */
  onSubmit: (field: SecretFieldHandle, fieldId: string) => Promise<void>;
  /** After a successful submit, once this dialog is dismissed. */
  onSaved?: () => void;
  /** The error to show for a failure, or null to show the generic one. */
  errorText?: (problem: unknown) => string | null;
}) {
  const {t} = useSettings();
  const overlay = useOverlay();
  const field = useRef<SecretFieldHandle>(null);
  const [fieldId] = useState(newSecretFieldId);
  const [busy, setBusy] = useState(false);
  const [failure, setFailure] = useState<DialogFailure | null>(null);
  useEffect(() => holdSecureScreen(), []);
  const submit = () => {
    const entry = field.current;
    if (!entry || busy) return;
    setBusy(true);
    setFailure(null);
    void onSubmit(entry, fieldId).then(() => { overlay.dismiss(); onSaved?.(); }, problem => {
      setBusy(false);
      setFailure({message: errorText?.(problem) ?? failureText(problem, t)});
    });
  };
  return <InlineDialog title={title} message={message} confirmLabel={confirmLabel} cancelLabel={t('cancel')} busy={busy}
    onCancel={overlay.dismiss} onConfirm={submit}>
    {children}
    <DialogField failure={failure} autoFocus>
      <SecretInput fieldRef={field} fieldId={fieldId} placeholder={placeholder} revealed={revealed} autoFocus onSubmitEditing={submit} />
      {failure ? <TakuText variant="caption/12-compact" color="destructive" accessibilityLiveRegion="polite">{failure.message}</TakuText> : null}
    </DialogField>
    {footer}
  </InlineDialog>;
}

/** The toast at the bottom of Settings: a design-system Toast, with an optional action beside it. */
export function ToastHost({toast}: {toast: {message: string; tone: ToastTone; action?: ToastAction} | null}) {
  const insets = useSafeAreaInsets();
  if (!toast) return null;
  return <View pointerEvents="box-none" style={{position: 'absolute', left: 0, right: 0, bottom: insets.bottom + space.section,
    flexDirection: 'row', justifyContent: 'center', alignItems: 'center', gap: space.small, paddingHorizontal: space.standard}}>
    <Toast tone={toast.tone} message={toast.message} style={{flexShrink: 1}} />
    {toast.action ? <Button label={toast.action.label} hierarchy="primary" size="compact" onPress={toast.action.onPress} /> : null}
  </View>;
}
