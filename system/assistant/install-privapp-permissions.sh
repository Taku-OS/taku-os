# Sourced by install.sh and install-desktop.sh (from this directory, with $ADB and $SERIAL set).
# Installs the privileged-permission allowlist at the path the ROM uses for it; without it a
# privileged AgentOSAssistant stops system_server at the next boot.
"$ADB" -s "$SERIAL" push privapp-permissions.xml /system_ext/etc/permissions/TakuAssistant.xml
"$ADB" -s "$SERIAL" shell 'chmod 644 /system_ext/etc/permissions/TakuAssistant.xml && restorecon /system_ext/etc/permissions/TakuAssistant.xml'
