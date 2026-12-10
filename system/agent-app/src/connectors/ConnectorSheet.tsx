/**
 * One app's sheet on the Connector page. It slides up from the bottom to half the page; the handle
 * drags it taller or back, and dragging it down or Close dismisses it.
 *
 * Not connected, it shows the app and the button that starts the sign-in (Connecting… while that
 * is being opened); a sign-in that could not be started says why above that button, which tries
 * again. The button stays at the foot of the sheet, and the content scrolls above it. Connected, it shows the account, the permission chosen for each kind of tool
 * with a menu to change it, every tool the app offers, and what the permissions mean; More holds
 * Disconnect.
 */
import React, {useEffect, useMemo, useRef, useState} from 'react';
import {ActivityIndicator, Animated, BackHandler, Easing, PanResponder, Platform, Pressable, ScrollView, StyleSheet, Text, View} from 'react-native';
import {GlassRim} from '../chat/ChatSurfaces';
import {ChromeIcon} from '../chat/ChromeIcon';
import {RoundButton} from '../chat/ChatOverlays';
import {chatColors, chatType, themedStyles} from '../chat/chatTheme';
import {chatText} from '../chat/chatText';
import {containsChinese} from '../theme';
import {ConnectorLogo} from './ConnectorLogo';
import {Spinner} from './Spinner';
import {connectorDescription, connectorErrorKey, connectorRisks, connectorSheetButton, connectorTileColor, connectorToolLabel,
  type ConnectorApp, type ConnectorPolicy, type ConnectorRisk} from './model';
import {useConnectorDetail, type ConnectorGateway} from './repository';

type Language = 'en' | 'zh';
type ViewHandle = React.ComponentRef<typeof View>;
type Menu = {kind: 'more'} | {kind: 'policy'; risk: ConnectorRisk; top: number; right: number};

const riskKeys = {read: 'connectorRiskRead', write: 'connectorRiskWrite', high_risk: 'connectorRiskHigh'} as const;
const policyKeys = {allow: 'connectorPolicyAllow', ask: 'connectorPolicyAsk', block: 'connectorPolicyBlock'} as const;
/** Actions/Attention foreground: dark in both themes. */
const ATTENTION_INK = '#1B1B1B';

export function ConnectorSheet({app, gateway, language, busy, connectError = '', height, topInset, bottomInset, still = false, onClose, onConnect, onDisconnect}: {
  app: ConnectorApp; gateway: ConnectorGateway; language: Language; busy: boolean;
  /** Why this app's sign-in could not be started, in words; empty when the last attempt went through. */
  connectError?: string;
  /** The page's height and its system insets: the sheet opens to half of it and drags up to just under the status bar. */
  height: number; topInset: number; bottomInset: number;
  /** Already open, without sliding up: the component catalog's still picture. */
  still?: boolean;
  onClose: () => void; onConnect: () => void; onDisconnect: () => void;
}) {
  const t = chatText(language);
  const connected = app.state === 'connected';
  const {detail, loading, error, saveError, permit} = useConnectorDetail(gateway, app.id, connected);
  const [menu, setMenu] = useState<Menu | null>(null);
  const [toolsOpen, setToolsOpen] = useState(false);
  const half = Math.round(height * 0.5), full = Math.max(half, height - topInset - 8);
  // A connected app has an account, permissions and tools to show: it opens tall.
  const opening = connected ? full : half;
  // How much of the sheet is on the page: `extent` is its height, `shift` slides it down below half.
  const [extent] = useState(() => new Animated.Value(opening));
  const [shift] = useState(() => new Animated.Value(still ? 0 : opening));
  const shown = useRef(opening);
  const closing = useRef(false);
  const dragStart = useRef(0);
  const sheetRef = useRef<ViewHandle>(null);

  const settle = (target: number) => {
    shown.current = target;
    Animated.timing(extent, {toValue: target, duration: 180, easing: Easing.out(Easing.cubic), useNativeDriver: false}).start();
    Animated.timing(shift, {toValue: 0, duration: 180, easing: Easing.out(Easing.cubic), useNativeDriver: true}).start();
  };
  const dismiss = () => {
    if (closing.current) return;
    closing.current = true;
    setMenu(null);
    Animated.timing(shift, {toValue: shown.current, duration: 180, easing: Easing.in(Easing.cubic), useNativeDriver: true}).start(() => onClose());
  };
  // Slides up when it appears; Back closes it. Both follow the sheet's own lifetime.
  const dismissRef = useRef(dismiss);
  useEffect(() => { dismissRef.current = dismiss; });
  useEffect(() => {
    if (!still) Animated.timing(shift, {toValue: 0, duration: 240, easing: Easing.out(Easing.cubic), useNativeDriver: true}).start();
    if (Platform.OS !== 'android') return;
    const back = BackHandler.addEventListener('hardwareBackPress', () => { dismissRef.current(); return true; });
    return () => back.remove();
  }, [shift, still]);
  // Once the app connects while the sheet is open, there is more to show: it grows to its tall size.
  const wasConnected = useRef(connected);
  useEffect(() => {
    if (connected && !wasConnected.current && !closing.current) settle(full);
    wasConnected.current = connected;
  });

  /** The handle: up for the tall sheet, back down to half, further down to dismiss. */
  const drag = useMemo(() => {
    const place = (dy: number) => {
      const size = Math.max(0, Math.min(full, dragStart.current - dy));
      extent.setValue(Math.max(half, size));
      shift.setValue(Math.max(0, half - size));
      return size;
    };
    // The responder's callbacks read the refs only while a drag runs, never during render.
    // eslint-disable-next-line react-hooks/refs
    return PanResponder.create({
      onStartShouldSetPanResponder: () => true,
      onMoveShouldSetPanResponder: () => true,
      onPanResponderGrant: () => { dragStart.current = shown.current; setMenu(null); },
      onPanResponderMove: (_event, gesture) => { place(gesture.dy); },
      onPanResponderRelease: (_event, gesture) => {
        const size = place(gesture.dy);
        shown.current = Math.max(half, size);
        if (size < half * 0.7 || gesture.vy > 1 && size <= half + 24) { dismissRef.current(); return; }
        settle(gesture.vy < -0.5 || gesture.vy <= 0.5 && size > (half + full) / 2 ? full : half);
      },
      onPanResponderTerminate: () => settle(shown.current >= (half + full) / 2 ? full : half),
    });
  // `settle` only reads refs and the two animated values, which never change.
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [half, full, extent, shift]);

  const openPolicy = (risk: ConnectorRisk, anchor: ViewHandle | null) => {
    if (!anchor || !sheetRef.current) return;
    sheetRef.current.measureInWindow((sheetX, sheetY, sheetWidth) => {
      anchor.measureInWindow((x, y, width, anchorHeight) => {
        setMenu({kind: 'policy', risk, top: y - sheetY + anchorHeight + 4, right: Math.max(16, sheetWidth - (x - sheetX + width))});
      });
    });
  };

  const button = connectorSheetButton(app, busy);
  const ground = connectorTileColor(app);
  const description = connectorDescription(app, language);
  const risks = detail ? connectorRisks.filter(risk => detail.counts[risk] > 0 || detail.tools.length === 0) : [];
  const total = detail?.tools.length ?? 0;
  return <View style={StyleSheet.absoluteFill} pointerEvents="box-none">
    <Animated.View style={[styles.scrim, {opacity: shift.interpolate({inputRange: [0, Math.max(1, half)], outputRange: [1, 0], extrapolate: 'clamp'})}]}>
      <Pressable testID="connector-sheet-scrim" accessibilityLabel={t('closeSheet')} style={StyleSheet.absoluteFill} onPress={dismiss}/>
    </Animated.View>
    <Animated.View style={[styles.anchor, {transform: [{translateY: shift}]}]} pointerEvents="box-none">
      <Animated.View ref={sheetRef} collapsable={false} testID={`connector-sheet-${app.id}`} accessibilityViewIsModal style={[styles.sheet, {height: extent}]}>
        <GlassRim radius={40}/>
        <View {...drag.panHandlers} testID="connector-sheet-handle" accessibilityRole="adjustable" accessibilityLabel={app.name} style={styles.handleZone}>
          <View style={styles.handle}/>
        </View>
        <View style={styles.header}>
          <RoundButton icon="close" label={t('closeSheet')} onPress={dismiss} testID="connector-sheet-close"/>
          {connected && <RoundButton icon="more" label={t('moreActions')} onPress={() => setMenu(current => current?.kind === 'more' ? null : {kind: 'more'})} testID="connector-sheet-more"/>}
        </View>
        <ScrollView keyboardShouldPersistTaps="handled" style={styles.scroll} contentContainerStyle={styles.body} onScrollBeginDrag={() => setMenu(null)}>
          <View style={styles.hero}>
            <View style={[styles.tile, {backgroundColor: ground}]}>
              <ConnectorLogo app={app} size={44}/>
              <GlassRim radius={20} ink={ground === '#FFFFFF' ? '#000000' : '#FFFFFF'}/>
            </View>
            <Text accessibilityRole="header" style={[chatType.headingXl(containsChinese(app.name)), styles.primary, styles.center]}>{app.name}</Text>
            {!!description && <Text style={[chatType.bodyLg(containsChinese(description)), styles.tertiary, styles.center]}>{description}</Text>}
          </View>
          {connected && <>
            <View style={styles.group}>
              <Text style={[chatType.bodyMd(language === 'zh'), styles.tertiary, styles.label]}>{t('connectorAccount')}</Text>
              <View style={styles.card}>
                <Text testID="connector-sheet-account" numberOfLines={1} style={[chatType.bodyLg(containsChinese(app.accountLabel ?? '')), styles.primary, styles.cardRow]}>
                  {app.accountLabel || t('connectorAccountLinked')}
                </Text>
              </View>
            </View>
            <View style={styles.group}>
              <Text style={[chatType.bodyMd(language === 'zh'), styles.tertiary, styles.label]}>{t('connectorPermissions')}</Text>
              <View style={styles.card}>
                {!detail && loading && <ActivityIndicator color={chatColors.textTertiary} style={styles.cardRow}/>}
                {risks.map((risk, index) => <PolicyRow key={risk} first={index === 0} language={language} label={t(riskKeys[risk])} count={detail!.tools.length ? detail!.counts[risk] : undefined}
                  value={t(policyKeys[detail!.permissions[risk]])} choosable={detail!.options[risk].length > 1} testID={`connector-policy-${risk}`}
                  onPress={anchor => { if (menu?.kind === 'policy' && menu.risk === risk) setMenu(null); else openPolicy(risk, anchor); }}/>)}
                {total > 0 && <Pressable testID="connector-tools-toggle" accessibilityRole="button" accessibilityState={{expanded: toolsOpen}} onPress={() => setToolsOpen(open => !open)}
                  style={({pressed}) => [styles.cardRow, styles.between, styles.rule, pressed && styles.pressed]}>
                  <Text style={[chatType.bodyLg(language === 'zh'), styles.secondary]}>{toolsOpen ? t('connectorHideTools') : t('connectorShowTools').replace('{n}', String(total))}</Text>
                  <View style={{transform: [{rotate: toolsOpen ? '-90deg' : '90deg'}]}}><ChromeIcon name="chevronRight" size={18} color={chatColors.textTertiary}/></View>
                </Pressable>}
                {toolsOpen && detail?.tools.map(tool => <View key={tool.tool} style={[styles.cardRow, styles.between, styles.rule, styles.toolRow]}>
                  <Text numberOfLines={1} style={[chatType.bodyMd(false), styles.primary, styles.grow]}>{connectorToolLabel(tool.tool)}</Text>
                  <Text numberOfLines={1} style={[chatType.bodyMd(language === 'zh'), styles.tertiary]}>{t(riskKeys[tool.risk])}</Text>
                </View>)}
                {!!detail?.toolsCode && <Text style={[chatType.bodyMd(language === 'zh'), styles.tertiary, styles.cardRow, styles.rule]}>{t('connectorToolsUnavailable')}</Text>}
              </View>
              {!!saveError && <Text testID="connector-permit-error" accessibilityLiveRegion="polite" style={[chatType.bodyMd(language === 'zh'), styles.error, styles.label]}>
                {t('connectorPermitFailed')}
              </Text>}
              <Text style={[chatType.bodySm(language === 'zh'), styles.tertiary, styles.label]}>
                {t(app.readOnly ? 'connectorReadOnlyNote' : 'connectorPermissionsNote')}
              </Text>
            </View>
          </>}
          {!!error && <Text accessibilityLiveRegion="polite" style={[chatType.bodyMd(language === 'zh'), styles.error, styles.center]}>{t(connectorErrorKey(error))}</Text>}
        </ScrollView>
        <View style={[styles.footer, {paddingBottom: bottomInset + 16}]}>
          {!!connectError && <Text testID="connector-sheet-error" accessibilityLiveRegion="polite" style={[chatType.bodyMd(language === 'zh'), styles.error, styles.center]}>{connectError}</Text>}
          <Pressable testID={`connector-sheet-${button}`} accessibilityRole="button" accessibilityState={{disabled: button === 'connected' || busy, busy}}
            disabled={button === 'connected' || busy} onPress={onConnect}
            style={({pressed}) => [styles.action, button === 'connect' ? styles.actionPrimary : button === 'authorize' ? styles.actionAttention
              : button === 'connecting' ? styles.actionSecondary : styles.actionDisabled, pressed && styles.pressed]}>
            {button === 'connecting' && <Spinner size={16} color={chatColors.textPrimary}/>}
            <Text numberOfLines={1} style={[chatType.bodyLgMedium(language === 'zh'), button === 'connect' ? styles.onPrimary : button === 'authorize' ? styles.onAttention
              : button === 'connecting' ? styles.primary : styles.placeholder]}>
              {t(button === 'connect' ? 'connectorConnect' : button === 'authorize' ? 'connectorAuthorize' : button === 'connecting' ? 'connectorConnecting' : 'connectorConnected')}
            </Text>
          </Pressable>
        </View>
        {menu && <Pressable accessibilityLabel={t('closeSheet')} style={StyleSheet.absoluteFill} onPress={() => setMenu(null)}/>}
        {menu?.kind === 'more' && <View accessibilityRole="menu" style={[styles.menu, styles.moreMenu]}>
          <GlassRim radius={24}/>
          <Pressable testID="connector-sheet-disconnect" accessibilityRole="menuitem" onPress={() => { setMenu(null); onDisconnect(); }}
            style={({pressed}) => [styles.menuRow, pressed && styles.pressed]}>
            <ChromeIcon name="trash" size={20}/>
            <Text style={[chatType.bodyLg(language === 'zh'), styles.destructive]}>{t('disconnect')}</Text>
          </Pressable>
        </View>}
        {menu?.kind === 'policy' && detail && <View accessibilityRole="menu" style={[styles.menu, {top: menu.top, right: menu.right}]}>
          <GlassRim radius={24}/>
          {detail.options[menu.risk].map((policy: ConnectorPolicy) => <Pressable key={policy} testID={`connector-policy-${menu.risk}-${policy}`} accessibilityRole="menuitem"
            accessibilityState={{selected: detail.permissions[menu.risk] === policy}} onPress={() => { setMenu(null); void permit(menu.risk, policy); }}
            style={({pressed}) => [styles.menuRow, pressed && styles.pressed]}>
            <View style={styles.check}>{detail.permissions[menu.risk] === policy && <ChromeIcon name="stepDone" size={16} color={chatColors.textPrimary}/>}</View>
            <Text style={[chatType.bodyLg(language === 'zh'), styles.primary]}>{t(policyKeys[policy])}</Text>
          </Pressable>)}
        </View>}
      </Animated.View>
    </Animated.View>
  </View>;
}

/** One kind of tool: its name and how many there are, and the permission in force as the menu's button. */
function PolicyRow({label, count, value, choosable, first, language, testID, onPress}: {
  label: string; count?: number; value: string; choosable: boolean; first: boolean; language: Language; testID: string; onPress: (anchor: ViewHandle | null) => void;
}) {
  const anchor = useRef<ViewHandle>(null);
  return <View style={[styles.cardRow, styles.between, !first && styles.rule]}>
    <View style={styles.inline}>
      <Text style={[chatType.bodyLg(language === 'zh'), styles.primary]}>{label}</Text>
      {count !== undefined && <Text style={[chatType.bodyLg(false), styles.tertiary]}>{count}</Text>}
    </View>
    <Pressable ref={anchor} collapsable={false} testID={testID} accessibilityRole="button" accessibilityLabel={`${label}: ${value}`} accessibilityState={{disabled: !choosable}}
      disabled={!choosable} hitSlop={12} onPress={() => onPress(anchor.current)} style={({pressed}) => [styles.inline, pressed && styles.pressed]}>
      <Text style={[chatType.bodyLg(language === 'zh'), styles.secondary]}>{value}</Text>
      {choosable && <View style={styles.down}><ChromeIcon name="chevronRight" size={14} color={chatColors.textTertiary}/></View>}
    </Pressable>
  </View>;
}

const styles = themedStyles(() => StyleSheet.create({
  scrim: {position: 'absolute', left: 0, top: 0, right: 0, bottom: 0, backgroundColor: chatColors.scrim},
  anchor: {position: 'absolute', left: 0, right: 0, bottom: 0},
  // Rounded/4xl on top, over the page's own ground.
  sheet: {borderTopLeftRadius: 40, borderTopRightRadius: 40, backgroundColor: chatColors.surfaceRaised, overflow: 'hidden'},
  handleZone: {height: 28, alignItems: 'center', justifyContent: 'center'},
  handle: {width: 40, height: 5, borderRadius: 9999, backgroundColor: chatColors.iconDisabled},
  header: {height: 40, paddingHorizontal: 16, flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between'},
  scroll: {flex: 1},
  body: {paddingHorizontal: 16, paddingTop: 8, paddingBottom: 24, gap: 24},
  hero: {alignItems: 'center', gap: 12, paddingHorizontal: 16},
  tile: {width: 72, height: 72, borderRadius: 20, alignItems: 'center', justifyContent: 'center', overflow: 'hidden', marginBottom: 4},
  group: {gap: 8},
  label: {paddingHorizontal: 16},
  card: {borderRadius: 24, backgroundColor: chatColors.fillControl, overflow: 'hidden'},
  cardRow: {minHeight: 52, paddingHorizontal: 16, paddingVertical: 14},
  toolRow: {minHeight: 44, paddingVertical: 10, paddingLeft: 28, gap: 12},
  rule: {borderTopWidth: StyleSheet.hairlineWidth, borderTopColor: chatColors.hairline},
  between: {flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between'},
  inline: {flexDirection: 'row', alignItems: 'center', gap: 8},
  down: {transform: [{rotate: '90deg'}]},
  // The action's own strip under the scrolling content, so no row ever passes behind the button.
  footer: {paddingHorizontal: 24, paddingTop: 12, gap: 12, alignItems: 'center'},
  // Mobile Button 40: a 40 dp pill, 16 dp text, 4 dp between icon and label.
  action: {minWidth: 144, height: 40, paddingHorizontal: 24, borderRadius: 9999, flexDirection: 'row', gap: 6, alignItems: 'center', justifyContent: 'center'},
  actionPrimary: {backgroundColor: chatColors.pill},
  actionAttention: {backgroundColor: chatColors.brand},
  actionSecondary: {backgroundColor: chatColors.fillControl},
  actionDisabled: {backgroundColor: chatColors.tagFill},
  menu: {position: 'absolute', minWidth: 182, padding: 8, borderRadius: 24, backgroundColor: chatColors.backdropFallback, overflow: 'hidden'},
  moreMenu: {top: 72, right: 16},
  menuRow: {height: 44, paddingHorizontal: 12, flexDirection: 'row', alignItems: 'center', gap: 12, borderRadius: 16},
  check: {width: 20, alignItems: 'center'},
  pressed: {opacity: 0.7},
  grow: {flex: 1, minWidth: 0},
  center: {textAlign: 'center'},
  primary: {color: chatColors.textPrimary},
  secondary: {color: chatColors.textSecondary},
  tertiary: {color: chatColors.textTertiary},
  placeholder: {color: chatColors.placeholder},
  onPrimary: {color: chatColors.pillText},
  onAttention: {color: ATTENTION_INK},
  destructive: {color: chatColors.destructive},
  error: {color: chatColors.textError},
}));
