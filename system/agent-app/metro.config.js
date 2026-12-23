const path = require('path');
const { getDefaultConfig } = require('expo/metro-config');
const config = getDefaultConfig(__dirname);
// The shared design system's generated tokens and icons, and its fonts, live outside this package.
config.watchFolders = [path.resolve(__dirname, '../design-system')];
module.exports = config;
