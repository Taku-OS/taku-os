/**
 * The chat sidebar ("Single Chat Flow" 0-0 1725:3008 while Taku works, 0-1 1725:2919 with a new
 * message): Settings and Close in the title row, Taku Bot (the main conversation) above Panels,
 * Plugins and Connector, then the Tasks with their own New task button, the archived ones behind an
 * entry at the end of the list, and a search field along the bottom.
 * A long press on a Task opens its menu (SidebarTaskMenu); Taku Bot has none.
 * It holds no chat state; the host passes the threads, the main conversation's state and the
 * actions, and slides it in and out.
 */
import React, {memo, useCallback, useEffect, useMemo, useRef, useState} from 'react';
import {Animated, BackHandler, Easing, FlatList, Keyboard, Platform, Pressable, StyleSheet, Text, TextInput, ToastAndroid, View} from 'react-native';
import * as Haptics from 'expo-haptics';
import {EdgeBlur} from '../native/EdgeBlur';
import {RowMotionView} from '../native/RowMotion';
import {useTaskPress} from './useTaskPress';
import {ChatDim} from './ChatDim';
import {GlassRim} from './ChatSurfaces';
import {ChromeIcon, type ChromeIconName} from './ChromeIcon';
import {DeleteCard, RoundButton, type MenuItem} from './ChatOverlays';
import {chatBlur, chatColors, chatDim, chatMetrics, chatMotion, chatType, themedStyles} from './chatTheme';
import {chatText} from './chatText';
import {latestRequest, listTime, matchingChats, taskAtWork, taskOrder} from './homeModel';
import {ListGeometry, type RowMotion} from './listMotion';
import type {GlassRect} from './renderStability';
import {DIALOG_CLOSE_MS, DIALOG_OPEN_MS, SidebarDialog} from './SidebarDialog';
import {LIFT_SCALE, MENU_CLOSE_MS, MENU_FADE_IN_MS, MENU_FADE_OUT_MS, MENU_OPEN_MS, SidebarTaskMenu, placeMenu, type CardExit} from './SidebarTaskMenu';
import {TakuBotAvatar, type TakuBotState} from './TakuBotAvatar';
import {taskStatusLabel} from './TaskStrip';
import {UNDO_FADE_MS, UndoBar} from './UndoBar';
import {useListMotion} from './useListMotion';
import {useMotionAllowed} from './useMotionAllowed';
import type {ThreadSummary} from '../model/session';
import {partitionThreads} from '../model/singleChat';
import {taskWork, type TaskBoard, type TaskState, type TaskStatus, type TaskWork} from '../model/taskStatus';
import {containsChinese} from '../theme';

type Language = 'en' | 'zh';

export type ChatSidebarActions = {
  /** Handed to every memoized Task row: keep its identity across renders. */
  openThread: (threadId: string) => void;
  openMainChat?: () => void;
  newChat: () => void;
  openSettings: () => void;
  /** The entry rows are memoized too: keep these three across renders. */
  openPanels: () => void;
  openPlugins: () => void;
  openConnectors: () => void;
  /** Among the archived ones at once, and archived for good a moment later unless [undoArchive] takes it back; [settleArchive] stops waiting. */
  archiveTask: (task: ThreadSummary) => void;
  undoArchive: () => void;
  settleArchive: () => void;
  /** Back among the Tasks. Rejects when the request was not taken; the Task then stays archived. */
  restoreTask: (task: ThreadSummary) => Promise<unknown>;
  /** Rejects when the request was not taken; the Task then stays in the list. */
  deleteTask: (threadId: string) => Promise<void>;
  pinTaskToTop: (threadId: string, pinned: boolean) => Promise<void>;
  /** What a Task is doing right now, whether its status is followed or not; null when nobody can say. */
  checkTask: (threadId: string) => Promise<TaskState | null>;
  close: () => void;
};

/**
 * A row of the list; its height until it has been laid out. An archived Task has a key of its own:
 * archiving and restoring one takes a row away and brings another. Without a Task it is the entry
 * the archived ones open under.
 */
type SidebarRow = {key: string; height: number; thread: ThreadSummary | null};
const ROW_HEIGHT = 72, ENTRY_HEIGHT = 48, ROW_GAP = 8;
const taskRow = (thread: ThreadSummary): SidebarRow => ({key: thread.id, height: ROW_HEIGHT, thread});
const archivedRow = (thread: ThreadSummary): SidebarRow => ({key: `archived:${thread.id}`, height: ROW_HEIGHT, thread});
const ARCHIVED: SidebarRow = {key: 'archived', height: ENTRY_HEIGHT, thread: null};

/** A Task lifted out of the list by a long press: its row as it was then, and the place on screen it was lifted from. */
type LiftedTask = {key: string; thread: ThreadSummary; status: TaskStatus | undefined; y: number; height: number; exit: CardExit | null};

/** The Task a delete dialog is about; [leaving] once it is answered, saying to the end what it said: whether the Task [works]. */
type Deleting = {thread: ThreadSummary; leaving: false} | {thread: ThreadSummary; leaving: true; works: boolean};

/** Held, Taku Bot does nothing: it has no menu, and without this its release would count as a tap. */
const nothing = () => {};

/** The search field: 48 dp, 16 dp above the gesture bar (or the keyboard). */
const SEARCH_HEIGHT = 48;

export function ChatSidebar({language, threads, archived, threadId, primaryThreadId = '', isMainChat = false, mainState = 'idle', taskStates, undoableArchive = '', historyError = '', insets, imeBottom, actions}: {
  language: Language; threads: readonly ThreadSummary[] | null; archived: readonly ThreadSummary[]; threadId: string; primaryThreadId?: string; isMainChat?: boolean;
  /** What the main conversation is doing, shown by Taku Bot. */
  mainState?: TakuBotState;
  taskStates?: TaskBoard['states'];
  /** The Task whose archive can still be undone; '' for none. */
  undoableArchive?: string; historyError?: string;
  insets: {top: number; bottom: number}; imeBottom: number; actions: ChatSidebarActions;
}) {
  const t = chatText(language);
  const [searching, setSearching] = useState(false);
  const [query, setQuery] = useState('');
  const [size, setSize] = useState({width: 0, height: 0});
  const field = useRef<React.ComponentRef<typeof TextInput>>(null);
  // Times are read when the sidebar opens; it is short-lived.
  const [now] = useState(() => Date.now());
  const leaveSearch = () => { setSearching(false); setQuery(''); field.current?.blur(); Keyboard.dismiss(); };
  useEffect(() => {
    if (!searching) return;
    const back = BackHandler.addEventListener('hardwareBackPress', () => { leaveSearch(); return true; });
    return () => back.remove();
  }, [searching]);
  const singleChat = Boolean(actions.openMainChat);
  const listThreads = useMemo(() => taskOrder(singleChat && threads ? partitionThreads(threads, primaryThreadId).taskThreads : threads ?? []),
    [singleChat, threads, primaryThreadId]);
  const archivedTasks = useMemo(() => singleChat ? partitionThreads(archived, primaryThreadId).taskThreads : archived, [singleChat, archived, primaryThreadId]);
  const [archivedOpen, setArchivedOpen] = useState(false);
  if (archivedOpen && !archivedTasks.length) setArchivedOpen(false);
  const chats = useMemo(() => matchingChats(listThreads, query), [listThreads, query]);
  const motion = useMotionAllowed();
  // The rows read this as they are pressed; a change of it must not draw them again.
  const rowMotion = useRef(motion);
  useEffect(() => { rowMotion.current = motion; }, [motion]);
  const headerBottom = insets.top + chatMetrics.header;
  const top = searching ? insets.top + 16 : headerBottom;
  const fieldBottom = searching ? imeBottom + 16 : insets.bottom + 16;
  const bottomSpace = fieldBottom + SEARCH_HEIGHT;
  const [lifted, setLifted] = useState<LiftedTask | null>(null);
  const rows = useMemo<readonly SidebarRow[]>(() => searching ? chats.map(taskRow) : [...listThreads.map(taskRow),
    ...(archivedTasks.length ? [ARCHIVED] : []), ...(archivedOpen ? archivedTasks.map(archivedRow) : [])], [searching, chats, listThreads, archivedTasks, archivedOpen]);
  const frame = {top, bottom: bottomSpace + 24, gap: ROW_GAP, viewport: size.height};
  const [geometry] = useState(() => new ListGeometry());
  const topOf = (key: string) => geometry.place(rows, frame).tops.get(key);
  // Its row gone while its menu was open (an agent removed it): the card goes too.
  const exit = lifted && (lifted.exit ?? (rows.some(row => row.key === lifted.key) ? null : 'leave'));
  // Where the card goes: a Task pinned, unpinned or restored to its place among the Tasks, any other to its row, wherever that is by now.
  const landing = lifted ? topOf(exit === 'fly' ? lifted.thread.id : lifted.key) ?? lifted.y : 0;
  // It flies there while that is in sight, and never across the edge of the list.
  const lands = motion && landing > top - 40 && landing < size.height - bottomSpace - 60;
  const flies = !!lifted && (exit === 'fly' || exit === 'back' && Math.abs(landing - lifted.y) > 0.5);
  const cardExit = !flies ? exit : lands ? 'fly' : 'leave';
  // Another search and the first listing are other lists; everything else is this one changing.
  const {motionOf, departed} = useListMotion({rows, scope: `${threads === null}/${searching}/${query}`, geometry, frame, motion,
    lifted: lifted && exit !== 'sink' ? {key: lifted.key, travels: cardExit !== 'leave'} : null});
  const measured = useCallback((key: string, height: number) => geometry.measured(key, height), [geometry]);
  const list = useRef<FlatList<SidebarRow>>(null);
  const revealing = useRef(false);
  const toggleArchived = () => { revealing.current = !archivedOpen; setArchivedOpen(!archivedOpen); };
  /** Once the archived Tasks are there, brings them into view, the entry they opened under included. */
  const revealArchived = () => {
    if (!revealing.current) return;
    revealing.current = false;
    const end = geometry.place(rows, frame, Infinity).scroll, entry = geometry.place(rows, frame, 0).tops.get(ARCHIVED.key) ?? end;
    list.current?.scrollToOffset({offset: Math.min(end, entry - top), animated: motion});
  };
  // The board's word on a Task is as old as its last read: the lifted Task is asked itself. [board] is what the board said when the
  // answer came; what it has come to say since is newer still.
  const [checked, setChecked] = useState<{id: string; state: TaskState | null; board: TaskState | undefined} | null>(null);
  const lastCheck = useRef(0), board = useRef(taskStates);
  useEffect(() => { board.current = taskStates; }, [taskStates]);
  const [menuHeight, setMenuHeight] = useState<number>();
  const [undoPlace, setUndoPlace] = useState<GlassRect | null>(null);
  const [deleting, setDeleting] = useState<Deleting | null>(null);
  const [deletion, setDeletion] = useState({busy: false, error: ''});
  const {checkTask, settleArchive} = actions;
  const lift = (key: string, thread: ThreadSummary) => {
    // Asking the row for its place would answer with the scroll offset React last heard of.
    const row = rows.find(one => one.key === key), y = topOf(key);
    if (!row || y === undefined) return;
    const check = ++lastCheck.current;
    setChecked(null);
    void checkTask(thread.id).then(state => { if (lastCheck.current === check) setChecked({id: thread.id, state, board: board.current?.[thread.id]}); });
    void Haptics.performAndroidHapticsAsync(Haptics.AndroidHaptics.Long_Press).catch(() => {});
    setMenuHeight(undefined);
    setLifted({key, thread, status: taskStates?.[thread.id]?.status, y, height: geometry.height(row), exit: null});
  };
  // Handed to the memoized rows, which must not draw again for a new list around them.
  const currentLift = useRef(lift);
  useEffect(() => { currentLift.current = lift; });
  const liftTask = useCallback((key: string, thread: ThreadSummary) => currentLift.current(key, thread), []);
  const exitMenu = useCallback((exit: CardExit) => setLifted(current => current && {...current, exit: current.exit ?? exit}), []);
  const closeMenu = useCallback(() => exitMenu('back'), [exitMenu]);
  const dropCard = useCallback(() => setLifted(null), []);
  // Leaving the sidebar is leaving the chance to undo.
  useEffect(() => () => settleArchive(), [settleArchive]);
  const report = () => { if (Platform.OS === 'android') ToastAndroid.show(t('taskActionFailed'), ToastAndroid.SHORT); };
  const confirmDelete = (thread: ThreadSummary) => {
    setDeletion({busy: true, error: ''});
    actions.deleteTask(thread.id).then(closeDialog, () => setDeletion({busy: false, error: t('taskActionFailed')}));
  };
  const closeDialog = () => setDeleting(current => current && {thread: current.thread, leaving: true, works: atWork(current.thread)});
  const cancelDelete = () => { if (!deletion.busy) closeDialog(); };
  // The lifted Task as it is now; one gone from both lists keeps the look it had.
  const liftedThread = lifted && ([listThreads, archivedTasks].flatMap(tasks => tasks.find(thread => thread.id === lifted.thread.id) ?? [])[0] ?? lifted.thread);
  const rowProps = (thread: ThreadSummary) => ({thread, language, current: thread.id === threadId, now, status: taskStates?.[thread.id]?.status});
  // A card on its way out keeps its look: archived, the Task is a different row by then.
  const cardProps = lifted && liftedThread && (exit === 'leave' ? {...rowProps(lifted.thread), status: lifted.status} : rowProps(liftedThread));
  const workOf = ({id}: ThreadSummary): TaskWork => checked?.id !== id ? 'unknown'
    : taskWork(taskStates?.[id] === checked.board ? checked.state : taskStates?.[id]);
  const atWork = (thread: ThreadSummary) => {
    const work = workOf(thread);
    return taskAtWork(thread, work === 'unknown' ? taskWork(taskStates?.[thread.id]) : work);
  };
  const remove = (thread: ThreadSummary) => { exitMenu('sink'); setDeletion({busy: false, error: ''}); setDeleting({thread, leaving: false}); };
  const menuItems: readonly MenuItem[] = !lifted || !liftedThread ? [] : lifted.key !== lifted.thread.id ? [
    {key: 'unarchive', label: t('unarchive'), icon: 'archive', onPress: () => { exitMenu('fly'); void actions.restoreTask(liftedThread).catch(report); }},
    {key: 'delete', label: t('panelDelete'), icon: 'trash', destructive: true, onPress: () => remove(liftedThread)},
  ] : [
    // As it was when lifted: the menu keeps its word while it closes over the changed Task.
    {key: 'pin', label: t(lifted.thread.pinnedToTop ? 'unpin' : 'pinToTop'), icon: lifted.thread.pinnedToTop ? 'unpin' : 'pinToTop',
      onPress: () => { exitMenu('fly'); void actions.pinTaskToTop(liftedThread.id, !lifted.thread.pinnedToTop).catch(report); }},
    // Archiving also stops a Task's background work, which nobody expects of it: only one known to be idle can be archived.
    {key: 'archive', label: t('archive'), icon: 'archive', disabled: workOf(liftedThread) !== 'idle',
      onPress: () => {
        setLifted({...lifted, thread: liftedThread, status: taskStates?.[liftedThread.id]?.status, exit: 'leave'});
        actions.archiveTask(liftedThread);
      }},
    {key: 'delete', label: t('panelDelete'), icon: 'trash', destructive: true, dividerBefore: true, onPress: () => remove(liftedThread)},
  ];
  const place = lifted && placeMenu(lifted, menuItems, {top, bottom: size.height - Math.max(imeBottom, 24), width: size.width}, menuHeight);
  // What the open menu needs blurred under it.
  const openGlass = place && !exit ? [place.menu] : null;
  // What is open over the sidebar. The dark and the blur behind it change together and in the same time, so that a dialog takes them over from the menu.
  const over = deleting && !deleting.leaving ? 'dialog' : lifted && !exit ? 'menu' : null;
  const overMs = over === 'dialog' ? DIALOG_OPEN_MS : over === 'menu' ? MENU_OPEN_MS : deleting ? DIALOG_CLOSE_MS : MENU_CLOSE_MS;
  const empty = threads === null && !historyError ? undefined : <Text style={[chatType.bodyMd(language === 'zh'), styles.tertiary, styles.empty]}>
    {historyError || (query.trim() ? t(singleChat ? 'noMatchingTasks' : 'noResults') : t(singleChat ? 'noTasks' : 'noChats'))}
  </Text>;
  const archivedEntry = {language, count: archivedTasks.length, open: archivedOpen, motion};
  const botLabel = mainState === 'idle' ? t('openMainChat') : `${t('openMainChat')}, ${t(mainState === 'working' ? 'botWorking' : 'botMessage')}`;
  const header = <RowMotionView motion={motionOf('')} style={styles.headerRow} onLayout={event => geometry.setHeader(event.nativeEvent.layout.height - ROW_GAP)}><View style={styles.listHeader}>
    {!searching && <>
      {actions.openMainChat && <Pressable testID="sidebar-main" accessibilityRole="button" accessibilityLabel={botLabel}
        accessibilityState={{selected: isMainChat}}
        onPress={actions.openMainChat} onLongPress={nothing} style={({pressed}) => [styles.bot, pressed && styles.pressedOpacity]}>
        <TakuBotAvatar state={mainState}/>
        <Text style={[chatType.bodyLg(language === 'zh'), styles.primary]}>{t('takuBot')}</Text>
      </Pressable>}
      <View>
        <NavRow icon="panels" label={t('panels')} testID="sidebar-panels" onPress={actions.openPanels}/>
        <NavRow icon="plugins" label={t('attachPlugins')} testID="sidebar-plugins" onPress={actions.openPlugins}/>
        <NavRow icon="connectors" label={t('connector')} testID="sidebar-connectors" onPress={actions.openConnectors}/>
      </View>
    </>}
    <View style={styles.sectionHead}>
      <Text accessibilityRole="header" numberOfLines={1} style={[chatType.bodyMd(language === 'zh'), styles.tertiary]}>
        {t(singleChat ? 'tasks' : 'recents')}
      </Text>
      {!searching && <Pressable testID="sidebar-new-chat" accessibilityRole="button" accessibilityLabel={t(singleChat ? 'newTask' : 'newChat')}
        onPress={actions.newChat} hitSlop={15} style={({pressed}) => pressed && styles.pressedOpacity}>
        <ChromeIcon name="newTask" size={18}/>
      </Pressable>}
    </View>
  </View></RowMotionView>;
  return <View style={styles.root} onLayout={({nativeEvent: {layout: {width, height}}}) => setSize({width, height})}>
    {/* What a Task's menu covers shows as a blur under its glass, the search field included; its delete dialog blurs all of it. */}
    <EdgeBlur style={StyleSheet.absoluteFill} glass={openGlass} glassRampMs={openGlass ? MENU_FADE_IN_MS : MENU_FADE_OUT_MS}
      uniformSigma={over === 'dialog' ? chatBlur.menuSigma : 0} rampMs={overMs} importantForAccessibility={over ? 'no-hide-descendants' : 'auto'}>
    {/* One child: an Expo native view is a LinearLayout, which lays a second one out beside the first, off the screen. */}
    <View style={styles.root}>
    {/* What the pill that takes an archive back lies on shows as a blur under it. */}
    <EdgeBlur style={StyleSheet.absoluteFill} glass={undoPlace} glassRampMs={UNDO_FADE_MS}>
    {/* The list blurs and fades progressively under the title row and the search field, and evenly behind a lifted Task. */}
    <EdgeBlur style={StyleSheet.absoluteFill} topSharp={top + 8} topFull={0}
      bottomSharp={size.height > 0 ? size.height - bottomSpace - 24 : -1} bottomFull={size.height} sigma={chatBlur.edgeSigma} fade
      uniformSigma={over === 'menu' ? chatBlur.menuSigma : 0} rampMs={overMs}>
      <FlatList ref={list} testID={searching ? 'sidebar-search-results' : 'chat-sidebar'} data={rows} keyExtractor={row => row.key}
        removeClippedSubviews={false} keyboardShouldPersistTaps="handled" keyboardDismissMode="on-drag" extraData={taskStates}
        onScroll={event => geometry.setScroll(event.nativeEvent.contentOffset.y)} scrollEventThrottle={16} onContentSizeChange={revealArchived}
        // Android flashes a scrollbar when the list appears; at the sidebar's edge the top blur would
        // smear it across the chat as it slides in (a light band, then a fading line at the right edge).
        showsVerticalScrollIndicator={false}
        contentContainerStyle={[styles.list, {paddingTop: top, paddingBottom: bottomSpace + 24}]}
        ListHeaderComponent={header}
        ListEmptyComponent={empty}
        renderItem={({item: {key, thread}}) => thread
          ? <TaskRow {...rowProps(thread)} rowKey={key} hidden={thread.id === lifted?.thread.id && exit !== 'sink'} motion={motionOf(key)} sinks={rowMotion}
            onOpen={actions.openThread} onLift={liftTask} onMeasure={measured}/>
          : <ArchivedEntry {...archivedEntry} rowMotion={motionOf(key)} onPress={toggleArchived}/>}/>
    </EdgeBlur>
    </EdgeBlur>
    {/* The rows that have just left their place, fading out where they were. */}
    {departed.map(({row: {key, thread}, top: y, motion: leaves}) => <View key={key} pointerEvents="none" importantForAccessibility="no-hide-descendants" style={[styles.departed, {top: y}]}>
      <RowMotionView motion={leaves}>{thread ? <TaskRowContent {...rowProps(thread)}/> : <ArchivedEntry {...archivedEntry}/>}</RowMotionView>
    </View>)}
    {!searching && <View style={[styles.header, {paddingTop: insets.top, height: headerBottom}]} pointerEvents="box-none">
      <RoundButton icon="sidebarSettings" iconSize={18} label={t('settings')} testID="sidebar-settings" onPress={actions.openSettings}/>
      <RoundButton icon="chevronRight" iconSize={18} label={t('closeSidebar')} testID="sidebar-close" onPress={actions.close}/>
    </View>}
    <View style={[styles.searchBar, {bottom: fieldBottom}]}>
      <View style={styles.searchField}>
        <GlassRim radius={SEARCH_HEIGHT / 2}/>
        <View style={styles.searchGlyph}><ChromeIcon name="searchField" size={18}/></View>
        <TextInput ref={field} testID="sidebar-search-input" value={query} onChangeText={setQuery} onFocus={() => setSearching(true)}
          placeholder={t('searchPlaceholder')} placeholderTextColor={chatColors.placeholder}
          accessibilityLabel={t(singleChat ? 'searchTasks' : 'searchChats')} returnKeyType="search"
          style={[chatType.bodyLg(containsChinese(query)), styles.primary, styles.searchInput]}/>
      </View>
      {searching && <RoundButton icon="close" label={t('closeSearch')} size={SEARCH_HEIGHT} testID="sidebar-search-close" onPress={leaveSearch}/>}
    </View>
    <UndoBar visible={!!undoableArchive} message={t('archived')} undo={t('undo')} bottom={bottomSpace + 16} motion={motion} onUndo={actions.undoArchive} onCover={setUndoPlace}/>
    </View>
    </EdgeBlur>
    <ChatDim alpha={over ? chatDim[over] : 0} ms={overMs}/>
    {lifted && cardProps && place && <SidebarTaskMenu key={`${lifted.thread.id}/${lifted.y}`} rowTop={lifted.y} place={place} items={menuItems}
      language={language} selected={cardProps.current} motion={motion} exit={cardExit} landing={landing}
      onMenuHeight={setMenuHeight} onExit={closeMenu} onClosed={dropCard}>
      <TaskRowContent {...cardProps}/>
    </SidebarTaskMenu>}
    {deleting && <SidebarDialog title={t('deleteTaskTitle')} keyboard={imeBottom > insets.bottom ? imeBottom : 0} leaving={deleting.leaving} onCancel={cancelDelete} onClosed={() => setDeleting(null)}>
      <DeleteCard title={t('deleteTaskTitle')} name={t('deleteTaskName').replace('{title}', taskTitle(deleting.thread, language))}
        body={t((deleting.leaving ? deleting.works : atWork(deleting.thread)) ? 'deleteWorkingTaskBody' : 'deleteTaskBody')} language={language}
        busy={deletion.busy} error={deletion.error} leaving={deleting.leaving} onCancel={cancelDelete} onConfirm={() => confirmDelete(deleting.thread)}/>
    </SidebarDialog>}
  </View>;
}

/** 0-0 entry rows: 48 dp, 24 dp icon, Body/lg. */
const NavRow = memo(function NavRow({icon, label, onPress, testID}: {icon: ChromeIconName; label: string; onPress: () => void; testID: string}) {
  return <Pressable testID={testID} accessibilityRole="button" onPress={onPress}
    style={({pressed}) => [styles.navRow, pressed && styles.pressed]}>
    <ChromeIcon name={icon}/>
    <Text numberOfLines={1} style={[chatType.bodyLg(containsChinese(label)), styles.primary]}>{label}</Text>
  </Pressable>;
});

type TaskRowProps = {thread: ThreadSummary; language: Language; current: boolean; now: number; status?: TaskStatus};

const taskTitle = (thread: ThreadSummary, language: Language) => thread.title || thread.preview || chatText(language)('newTask');

/** What a Task row says: its status in place of the time while it needs the user or is at work, and no request that only repeats the title. */
function taskRowText({thread, language, current, now, status}: TaskRowProps) {
  const title = taskTitle(thread, language), request = latestRequest(thread);
  const badge = status === 'needsYou' || status === 'inProgress' ? taskStatusLabel(status, language) : null;
  return {title, request: request === title ? '' : request, badge, unread: !!thread.unread && !current,
    time: badge ? '' : listTime(thread.activityAt || thread.updatedAt, now, language)};
}

/**
 * 0-0 / 0-1 Task rows: the title (generated from the first request) with its time, then the
 * user's latest message, with an orange dot while a reply is unread. A Task that needs the user
 * or is at work shows that status in place of the time; a pinned one has a pin before either. The
 * card a row lifts into shows the same.
 */
function TaskRowContent(props: TaskRowProps) {
  const {thread, language} = props, {title, request, badge, time, unread} = taskRowText(props);
  return <View style={styles.task}>
    <View style={styles.taskLine}>
      <Text numberOfLines={1} style={[chatType.bodyLg(containsChinese(title)), styles.primary, styles.grow]}>{title}</Text>
      <View style={styles.meta}>
        {thread.pinnedToTop && <ChromeIcon name="pinToTop" size={14} color={chatColors.placeholder}/>}
        {badge ? <Text numberOfLines={1} style={[chatType.bodySm(language === 'zh'), {color: badge.color}]}>{badge.text}</Text>
          : !!time && <Text numberOfLines={1} style={[chatType.bodySm(language === 'zh'), styles.time]}>{time}</Text>}
      </View>
    </View>
    {(!!request || unread) && <View style={styles.requestLine}>
      <Text numberOfLines={1} style={[chatType.bodyMd(containsChinese(request)), styles.tertiary, styles.grow]}>{request}</Text>
      {unread && <View testID={`unread-${thread.id}`}><ChromeIcon name="unreadDot" size={8}/></View>}
    </View>}
  </View>;
}

/** The end of the Tasks: how many are archived, and under it, once open, which. */
function ArchivedEntry({language, count, open, motion, rowMotion, onPress}: {
  language: Language; count: number; open: boolean; motion: boolean; rowMotion?: RowMotion; onPress?: () => void;
}) {
  const label = chatText(language)('archived');
  const [turn] = useState(() => new Animated.Value(open ? 1 : 0));
  useEffect(() => {
    Animated.timing(turn, {toValue: open ? 1 : 0, duration: motion ? 220 : 0, easing: Easing.bezier(...chatMotion.drawerEase), useNativeDriver: true}).start();
  }, [open, motion, turn]);
  return <RowMotionView motion={rowMotion}>
    <Pressable testID="sidebar-archived" accessibilityRole="button" accessibilityLabel={`${label}, ${count}`} accessibilityState={{expanded: open}}
      onPress={onPress} style={({pressed}) => [styles.navRow, pressed && styles.pressed]}>
      <ChromeIcon name="archive"/>
      <Text numberOfLines={1} style={[chatType.bodyLg(language === 'zh'), styles.primary, styles.grow]}>{label}</Text>
      <View style={styles.meta}>
        <Text style={[chatType.bodySm(false), styles.time]}>{count}</Text>
        <Animated.View style={{transform: [{rotate: turn.interpolate({inputRange: [0, 1], outputRange: ['0deg', '90deg']})}]}}>
          <ChromeIcon name="chevronRight" size={14}/>
        </Animated.View>
      </View>
    </Pressable>
  </RowMotionView>;
}

/** A tap opens the Task; a long press (TalkBack: its long-press action) lifts the row, which sinks a little under the finger until then. */
const TaskRow = memo(function TaskRow({rowKey, hidden, motion, sinks, onOpen, onLift, onMeasure, ...props}: TaskRowProps & {
  rowKey: string;
  /** Its card is up. */
  hidden: boolean;
  /** How it moves with a change of the list. */
  motion?: RowMotion;
  /** Whether it may sink under the finger. */
  sinks: React.RefObject<boolean>;
  onOpen: (threadId: string) => void; onLift: (key: string, thread: ThreadSummary) => void; onMeasure: (key: string, height: number) => void;
}) {
  const {thread, language, current} = props, t = chatText(language);
  const {title, request, badge, time, unread} = taskRowText(props);
  const [scale] = useState(() => new Animated.Value(1));
  const sink = () => {
    if (sinks.current) Animated.timing(scale, {toValue: LIFT_SCALE, delay: 60, duration: 440, easing: Easing.bezier(0.3, 0, 0.4, 1), useNativeDriver: true}).start();
  };
  const rise = () => Animated.timing(scale, {toValue: 1, duration: 190, easing: Easing.bezier(...chatMotion.drawerEase), useNativeDriver: true}).start();
  const lift = () => onLift(rowKey, thread);
  const touches = useTaskPress(lift, () => onOpen(thread.id));
  return <View onLayout={event => onMeasure(rowKey, event.nativeEvent.layout.height)} style={hidden && styles.hidden}>
    <RowMotionView motion={motion}><Animated.View style={{transform: [{scale}]}}>
      <Pressable accessibilityRole="button" accessibilityState={{selected: current}}
        accessibilityLabel={[title, badge?.text ?? time, request, unread ? t('unread') : '', thread.pinnedToTop ? t('pinnedToTop') : ''].filter(Boolean).join(', ')}
        accessibilityActions={[{name: 'longpress', label: t('moreActions')}]} onAccessibilityAction={lift}
        {...touches} onPressOut={rise}
        onPressIn={event => { touches.onPressIn(event); sink(); }}
        style={({pressed}) => [styles.rowFill, current && styles.current, pressed && styles.pressed]}>
        <TaskRowContent {...props}/>
      </Pressable>
    </Animated.View></RowMotionView>
  </View>;
});

const styles = themedStyles(() => StyleSheet.create({
  root: {flex: 1},
  // 16 dp sides; rows keep their own 8 dp inset (0-0 col 1725:3063).
  list: {paddingHorizontal: chatMetrics.side, gap: ROW_GAP},
  // Takes in the space beside and below it: New task's `hitSlop` reaches there, and React Native takes
  // no touch outside a view that clips its children, as RowMotionView does. Not clipping instead makes
  // Android take twice as long over each frame of the working badge behind an open menu. The padding is
  // the child's: an Expo native view puts its child at its own corner whatever its padding.
  headerRow: {marginHorizontal: -chatMetrics.side, marginBottom: -ROW_GAP},
  listHeader: {gap: 24, paddingHorizontal: chatMetrics.side, paddingBottom: ROW_GAP},
  bot: {alignSelf: 'center', alignItems: 'center', gap: 8},
  navRow: {flexDirection: 'row', alignItems: 'center', gap: 8, height: 48, paddingHorizontal: 8, borderRadius: 8},
  sectionHead: {flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', paddingHorizontal: 8, minHeight: 20},
  task: {paddingHorizontal: 8, paddingVertical: 12, gap: 4},
  rowFill: {borderRadius: 8},
  hidden: {opacity: 0},
  departed: {position: 'absolute', left: chatMetrics.side, right: chatMetrics.side},
  taskLine: {flexDirection: 'row', alignItems: 'center', gap: 12},
  meta: {flexDirection: 'row', alignItems: 'center', gap: 4},
  requestLine: {flexDirection: 'row', alignItems: 'center', gap: 16},
  time: {color: chatColors.placeholder},
  current: {backgroundColor: chatColors.selection},
  empty: {paddingHorizontal: 8, paddingVertical: 8},
  header: {position: 'absolute', left: 0, right: 0, top: 0, flexDirection: 'row', alignItems: 'center',
    justifyContent: 'space-between', paddingHorizontal: chatMetrics.side},
  searchBar: {position: 'absolute', left: chatMetrics.side + 8, right: chatMetrics.side + 8, flexDirection: 'row', alignItems: 'center', gap: 12},
  searchField: {flex: 1, height: SEARCH_HEIGHT, flexDirection: 'row', alignItems: 'center', gap: 4, paddingHorizontal: 12, paddingVertical: 8,
    borderRadius: SEARCH_HEIGHT / 2, backgroundColor: chatColors.glass},
  searchGlyph: {width: 32, height: 32, alignItems: 'center', justifyContent: 'center'},
  searchInput: {flex: 1, paddingVertical: 0},
  pressed: {backgroundColor: chatColors.fillControl},
  pressedOpacity: {opacity: 0.7},
  primary: {color: chatColors.textPrimary},
  tertiary: {color: chatColors.textTertiary},
  grow: {flex: 1},
}));
