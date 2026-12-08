import {AppRegistry, Platform} from 'react-native';
import 'expo-router/entry';
import FeedCardRoot from './src/feed/FeedCardRoot';
import PanelRoot from './src/panels/PanelRoot';
import MyProjectsPanel from './src/steward/MyProjectsPanel';
import FeedEntryCard from './src/steward/FeedEntryCard';
import SessionRoot from './src/steward/SessionRoot';
import {feedGenerationTask} from './src/feed/feedGenerationTask';

// Taku Home hosts one React surface per feed card and per panel page (modules/taku-home/CONTRACT.md).
AppRegistry.registerComponent('TakuFeedCard', () => FeedCardRoot);
AppRegistry.registerComponent('TakuPanel', () => PanelRoot);
// My projects: Home's built-in page and its Feed card (modules/taku-home/CONTRACT.md "My projects").
AppRegistry.registerComponent('TakuMyProjects', () => MyProjectsPanel);
AppRegistry.registerComponent('TakuMyProjectsCard', () => FeedEntryCard);
// One session on its own light window (StewardSessionActivity), outside the chat host's router.
AppRegistry.registerComponent('TakuStewardSession', () => SessionRoot);
if (Platform.OS === 'android') {
  AppRegistry.registerHeadlessTask('TakuFeedGeneration', () => feedGenerationTask);
}
