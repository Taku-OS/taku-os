import {useState, type ReactNode} from 'react';
import {ScrollView, View} from 'react-native';
import {StatusBar} from 'expo-status-bar';
import {SafeAreaView} from 'react-native-safe-area-context';
import {
  Button, Divider, FloatingControl, GlassSurface, Header, IconButton, ListGroup, ListRow, MenuItem, PopupMenu, SearchField, StatusIndicator,
  TakuIcon, TakuText, TakuThemeProvider, TextField, Toast, Toggle, iconGlyphs, palette, space, useTakuTheme,
  type ButtonHierarchy, type ButtonSize, type GlassPreset, type IconName,
} from '../design-system';

function Section({title, children}: {title: string; children: ReactNode}) {
  return (
    <View style={{gap: space.regular}}>
      <TakuText variant="label/14" color="tertiary">{title}</TakuText>
      {children}
    </View>
  );
}

/** Figma's glass sample: the Taku mark behind a 24-radius surface of each preset. */
function GlassSample({preset}: {preset: GlassPreset}) {
  const {colors} = useTakuTheme();
  return (
    <View style={{gap: space.small}}>
      <View style={{width: 168, height: 124, overflow: 'hidden', borderRadius: 24, backgroundColor: colors.backgrounds.primary}}>
        <View style={{position: 'absolute', left: 22, top: 4, width: 44, height: 140, backgroundColor: colors.labels.solid,
          transform: [{skewY: '-40deg'}]}} />
        <View style={{position: 'absolute', left: 92, top: 48, width: 64, height: 64, borderRadius: 32, backgroundColor: palette.accent.brand}} />
        <GlassSurface preset={preset} radius={24} style={{position: 'absolute', left: 10, top: 10, right: 10, bottom: 10}} />
      </View>
      <TakuText variant="caption/12-compact" color="tertiary">{preset}</TakuText>
    </View>
  );
}

function Specimens() {
  const [on, setOn] = useState(true);
  const [query, setQuery] = useState('Figma');
  const hierarchies: ButtonHierarchy[] = ['attention', 'primary', 'secondary', 'tertiary'];
  const sizes: ButtonSize[] = ['compact', 'default', 'comfortable'];
  return (
    <ScrollView style={{flex: 1}} contentContainerStyle={{padding: space.standard, gap: space.section}}>
      <Header title="New side task" leading={{icon: 'burger', accessibilityLabel: 'Menu', onPress: () => {}}}
        trailing={{icon: 'collapse', accessibilityLabel: 'Collapse', onPress: () => {}}} />
      <Section title="Glass">
        <View style={{flexDirection: 'row', flexWrap: 'wrap', gap: space.regular}}>
          {(['clear', 'light', 'soft', 'compactSurfaces', 'popupMenu'] as const).map((preset) => <GlassSample key={preset} preset={preset} />)}
        </View>
      </Section>
      <Section title="Buttons">
        {hierarchies.map((hierarchy) => (
          <View key={hierarchy} style={{flexDirection: 'row', flexWrap: 'wrap', gap: space.small, alignItems: 'center'}}>
            {sizes.map((size) => <Button key={size} label="Button" hierarchy={hierarchy} size={size} icon="arrowRight" />)}
            <Button label="Button" hierarchy={hierarchy} disabled />
            <IconButton icon="arrowRight" accessibilityLabel="Next" hierarchy={hierarchy} />
          </View>
        ))}
      </Section>
      <Section title="Floating controls">
        <View style={{flexDirection: 'row', gap: space.small, alignItems: 'center'}}>
          {(['large', 'medium', 'small'] as const).map((size) => <FloatingControl key={size} icon="plus" accessibilityLabel="Add" size={size} />)}
          {(['large', 'medium', 'small'] as const).map((size) => <FloatingControl key={'s' + size} icon="plus" accessibilityLabel="Add" size={size} variant="solid" />)}
        </View>
      </Section>
      <Section title="Inputs">
        <TextField label="Name" placeholder="Enter a value" />
        <TextField label="Name" value="Alex Morgan" error="Helper text" />
        <TextField label="Password" value="secret password" secure />
        <SearchField placeholder="Search plugins" value={query} onChangeText={setQuery} onClear={() => setQuery('')} />
        <View style={{flexDirection: 'row', gap: space.standard, alignItems: 'center'}}>
          {(['large', 'medium', 'small'] as const).map((size) => <Toggle key={size} size={size} value={on} onValueChange={setOn} accessibilityLabel="Toggle" />)}
          <Toggle value={false} accessibilityLabel="Off" />
          <Toggle value disabled accessibilityLabel="Disabled" />
        </View>
      </Section>
      <Section title="Settings & lists">
        <ListGroup title="Settings">
          <ListRow label="Main assistant" value="GPT-6.1 Sol" />
          <ListRow type="toggle" label="Voice replies" note="Speak answers aloud" selected={on} onValueChange={setOn} />
          <ListRow type="select" label="Follow system" selected />
          <ListRow type="secret" label="API key" value="••••••••" />
          <ListRow type="external" label="Privacy policy" />
          <ListRow type="info" label="Version" value="1.4.4" />
          <ListRow type="destructive" label="Sign out" />
          <ListRow type="nav" label="Disabled" disabled />
        </ListGroup>
        <View style={{flexDirection: 'row', gap: space.section}}>
          <StatusIndicator tone="active" label="Connected" />
          <StatusIndicator tone="idle" label="Not connected" />
          <StatusIndicator tone="error" label="Connection failed" />
        </View>
      </Section>
      <Section title="Menus">
        <MenuItem icon="panels" label="Panels" />
        <MenuItem icon="panels" label="Selected" selected />
        <MenuItem icon="panels" label="Disabled" disabled />
        <View style={{flexDirection: 'row', gap: space.standard, alignItems: 'flex-start'}}>
          <PopupMenu actions={[{label: 'Camera', icon: 'camera', onPress: () => {}}, {label: 'Photos', icon: 'photos', onPress: () => {}},
            {label: 'Files', icon: 'fileAttachment', onPress: () => {}}, {label: 'Plugins', icon: 'plugins', onPress: () => {}}]} />
          <PopupMenu actions={[{label: 'Rename', icon: 'edit', onPress: () => {}}, {label: 'Edit with Taku', icon: 'ai', onPress: () => {}},
            {label: 'Delete', icon: 'trash', destructive: true, onPress: () => {}}]} />
        </View>
      </Section>
      <Section title="Feedback">
        <Toast tone="success" message="Connection refreshed" />
        <Toast tone="error" message="Connection failed. Try again." />
        <Toast tone="info" message="Your changes are syncing." />
      </Section>
      <Section title="Text">
        {(['title/24', 'emphasis/48', 'label/16', 'body/16', 'body/16-24', 'caption/12-compact'] as const).map((name) => (
          <TakuText key={name} variant={name}>{name} the quick brown fox · 设计系统</TakuText>
        ))}
      </Section>
      <Section title="Icons">
        <View style={{flexDirection: 'row', flexWrap: 'wrap', gap: space.regular}}>
          {(Object.keys(iconGlyphs) as IconName[]).map((name) => <TakuIcon key={name} name={name} size={24} />)}
        </View>
      </Section>
      <Divider />
    </ScrollView>
  );
}

/** The page behind the specimens: the canvas inside the safe area, with system bar icons that read on it. */
function Page({appearance, children}: {appearance: 'light' | 'dark'; children: ReactNode}) {
  const {colors} = useTakuTheme();
  return (
    <SafeAreaView style={{flex: 1, backgroundColor: colors.backgrounds.canvas}}>
      <StatusBar style={appearance === 'dark' ? 'light' : 'dark'} />
      {children}
    </SafeAreaView>
  );
}

/** `?design=light|dark`: every design-system component in one appearance. */
export function DesignSystemShot({appearance}: {appearance: 'light' | 'dark'}) {
  return <TakuThemeProvider appearance={appearance}><Page appearance={appearance}><Specimens /></Page></TakuThemeProvider>;
}
