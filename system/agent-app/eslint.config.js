const {defineConfig} = require('eslint/config');
const expo = require('eslint-config-expo/flat');

module.exports = defineConfig([
  expo,
  {
    // Node-only CommonJS tooling (install/build scripts, config plugins, tests).
    files: ['**/*.cjs', 'plugins/**/*.js', '*.config.js'],
    languageOptions: {sourceType: 'commonjs', globals: {__dirname: 'readonly', __filename: 'readonly'}},
  },
  {
    // Joined into one module with the call of them, see cards/PartsAuthor.kt. The functions are for the formulas in that call.
    files: ['modules/taku-home/android/src/main/assets/parts/*.js'],
    rules: {'no-unused-vars': ['warn', {varsIgnorePattern: '^(tally|timer|checklist|calculation|readings|floor|ceil|min|max|abs|sqrt|round|fahrenheit|celsius)$'}]},
  },
  {ignores: ['android/**', 'modules/*/android/build/**', 'ios/**', 'out/**', 'dist/**', 'src/theme/icons.json', 'modules/taku-home/voice-effects/effects/**']},
]);
