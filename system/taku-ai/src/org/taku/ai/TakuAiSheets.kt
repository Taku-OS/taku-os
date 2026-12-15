package org.taku.ai

import android.content.Context
import android.graphics.Color
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

internal object TakuAiSheets {

    fun openSceneBindingSheet(
        context: Context,
        style: TakuAiStyle,
        scene: String,
        state: SystemAiState,
        onSelectGroup: (String) -> Unit,
        onSelectModel: (String) -> Unit,
    ) {
        val currentBinding = state.bindings[scene].orEmpty()
        val sheet = TakuSheet(
            context,
            style,
            title = TakuAiLabels.sceneTitle(scene),
            subtitle = "Select a model group or a specific model for this feature.",
        )

        val compatGroups = state.groups.filter { TakuAiLabels.compatibleGroup(scene, it, state.models) }
        if (compatGroups.isNotEmpty()) {
            sheet.body.addView(style.sectionLabel("Model groups"))
            compatGroups.forEach { group ->
                val selected = currentBinding == "group/${group.id}"
                val memberDesc = group.members.take(3).joinToString(" → ") { TakuAiLabels.modelDisplayName(it, state.models) }
                    .ifEmpty { "No members" }
                sheet.body.addView(optionRow(context, style, TakuAiLabels.groupDisplayName(group), memberDesc, selected) {
                    sheet.dismiss()
                    onSelectGroup(group.id)
                })
            }
        }

        val compatModels = state.models.filter { TakuAiLabels.compatibleModel(scene, it) }
        if (compatModels.isNotEmpty()) {
            sheet.body.addView(style.sectionLabel("Direct models"))
            compatModels.forEach { model ->
                val selected = currentBinding == model.id
                val caps = buildList {
                    if (model.textInput) add("Text")
                    if (model.imageInput) add("Vision")
                    if (model.kind == "decision") add("Decision")
                }.joinToString(" · ")
                sheet.body.addView(optionRow(context, style, TakuAiLabels.modelDisplayName(model.id, state.models), caps.ifEmpty { model.id }, selected) {
                    sheet.dismiss()
                    onSelectModel(model.id)
                })
            }
        }

        if (compatGroups.isEmpty() && compatModels.isEmpty()) {
            sheet.body.addView(TextView(context).apply {
                text = "No compatible models available for this scene. Add a provider in Accounts first."
                setTextColor(style.muted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = style.bodyFont
                setPadding(style.dp(4), style.dp(8), style.dp(4), style.dp(12))
            })
        }
        sheet.show()
    }

    fun openGroupEditorSheet(
        context: Context,
        style: TakuAiStyle,
        existing: AiGroup?,
        models: List<AiModel>,
        onSave: (id: String, name: String, members: List<String>) -> Unit,
        onDelete: ((String) -> Unit)? = null,
    ) {
        val selectableModels = models.filter { !it.id.startsWith("group/") }
        val chosen = ArrayList<String>(existing?.members ?: emptyList())
        val isBuiltIn = existing != null && existing.id.startsWith("default-")

        val sheet = TakuSheet(
            context,
            style,
            title = if (existing == null) "New model group" else TakuAiLabels.groupDisplayName(existing),
            subtitle = "Models are tried in priority order with automatic fallback.",
        )

        val nameInput = EditText(context).apply {
            hint = "Group name (e.g. Fast Vision)"
            setText(existing?.let { TakuAiLabels.groupDisplayName(it) } ?: "")
            isEnabled = !isBuiltIn
            setTextColor(style.ink)
            setHintTextColor(style.subtle)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = style.bodyFont
            background = style.rounded(style.wall, 14f, style.border, 1f)
            setPadding(style.dp(14), style.dp(12), style.dp(14), style.dp(12))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = style.dp(12)
            }
        }
        sheet.body.addView(nameInput)

        val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        sheet.body.addView(listContainer)

        fun renderMembers() {
            listContainer.removeAllViews()
            listContainer.addView(style.sectionLabel("Priority order (${chosen.size})"))
            if (chosen.isEmpty()) {
                listContainer.addView(TextView(context).apply {
                    text = "Tap any model below to add it to this fallback chain."
                    setTextColor(style.muted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    typeface = style.bodyFont
                    setPadding(style.dp(4), style.dp(4), style.dp(4), style.dp(10))
                })
            } else {
                chosen.forEachIndexed { idx, mid ->
                    val row = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        background = style.rounded(style.wall, 14f, style.border, 1f)
                        setPadding(style.dp(12), style.dp(10), style.dp(10), style.dp(10))
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = style.dp(8)
                        }
                    }
                    row.addView(style.pill("#${idx + 1}", style.accentSoft, style.accent, textSizeSp = 11f, padH = 8, padV = 3))
                    row.addView(TextView(context).apply {
                        text = TakuAiLabels.modelDisplayName(mid, models)
                        setTextColor(style.ink)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                        typeface = style.mediumFont
                        setPadding(style.dp(10), 0, style.dp(8), 0)
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    if (idx > 0) {
                        row.addView(style.pill("↑", style.card, style.ink, style.border, textSizeSp = 12f, padH = 9, padV = 4).apply {
                            setOnClickListener {
                                val prev = chosen[idx - 1]
                                chosen[idx - 1] = mid
                                chosen[idx] = prev
                                renderMembers()
                            }
                        })
                    }
                    row.addView(View(context).apply { layoutParams = LinearLayout.LayoutParams(style.dp(6), 1) })
                    row.addView(style.pill("×", style.dangerSoft, style.danger, textSizeSp = 12f, padH = 9, padV = 4).apply {
                        setOnClickListener {
                            chosen.removeAt(idx)
                            renderMembers()
                        }
                    })
                    listContainer.addView(row)
                }
            }

            val remaining = selectableModels.filter { it.id !in chosen }
            if (remaining.isNotEmpty()) {
                listContainer.addView(style.sectionLabel("Add models"))
                remaining.forEach { m ->
                    listContainer.addView(optionRow(context, style, TakuAiLabels.modelDisplayName(m.id, models), m.id, false, trailing = "+ Add") {
                        chosen.add(m.id)
                        renderMembers()
                    })
                }
            }
        }
        renderMembers()

        val errorView = TextView(context).apply {
            setTextColor(style.danger)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = style.bodyFont
            visibility = View.GONE
            setPadding(style.dp(4), style.dp(8), style.dp(4), style.dp(4))
        }
        sheet.body.addView(errorView)

        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = style.dp(14)
            }
        }
        if (existing != null && !isBuiltIn && onDelete != null) {
            actions.addView(style.button("Delete", destructive = true) {
                sheet.dismiss()
                onDelete(existing.id)
            })
            actions.addView(View(context).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        }
        actions.addView(style.button("Save", primary = true) {
            val name = nameInput.text.toString().trim()
            if (name.isEmpty()) {
                errorView.text = "Enter a group name."
                errorView.visibility = View.VISIBLE
                return@button
            }
            if (chosen.isEmpty()) {
                errorView.text = "Select at least one model."
                errorView.visibility = View.VISIBLE
                return@button
            }
            sheet.dismiss()
            onSave(existing?.id.orEmpty(), name, chosen.toList())
        })
        sheet.body.addView(actions)
        sheet.show()
    }

    fun openTakuPasswordSheet(
        context: Context,
        style: TakuAiStyle,
        onSubmit: (email: String, password: String) -> Unit,
    ) {
        val sheet = TakuSheet(
            context,
            style,
            title = "Sign in to Taku Credits",
            subtitle = "Your password is sent directly over a read-only descriptor and never logged.",
            secure = true,
        )
        val emailInput = EditText(context).apply {
            hint = "Email address"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            setTextColor(style.ink)
            setHintTextColor(style.subtle)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = style.bodyFont
            background = style.rounded(style.wall, 14f, style.border, 1f)
            setPadding(style.dp(14), style.dp(12), style.dp(14), style.dp(12))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = style.dp(10)
            }
        }
        val passInput = EditText(context).apply {
            hint = "Password"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setTextColor(style.ink)
            setHintTextColor(style.subtle)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = style.bodyFont
            background = style.rounded(style.wall, 14f, style.border, 1f)
            setPadding(style.dp(14), style.dp(12), style.dp(14), style.dp(12))
            setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = style.dp(10)
            }
        }
        val err = TextView(context).apply {
            setTextColor(style.danger)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            visibility = View.GONE
            setPadding(style.dp(4), 0, style.dp(4), style.dp(10))
        }
        sheet.body.addView(emailInput)
        sheet.body.addView(passInput)
        sheet.body.addView(err)
        sheet.body.addView(style.button("Sign in", primary = true) {
            val email = emailInput.text.toString().trim()
            val pass = passInput.text.toString()
            if (email.isEmpty() || pass.isEmpty()) {
                err.text = "Enter both email and password."
                err.visibility = View.VISIBLE
                return@button
            }
            passInput.setText("")
            sheet.dismiss()
            onSubmit(email, pass)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        })
        sheet.show()
    }

    fun openSaveKeySheet(
        context: Context,
        style: TakuAiStyle,
        existing: SavedApiKey?,
        onSubmit: (key: String, id: String, ref: String) -> Unit,
    ) {
        val sheet = TakuSheet(
            context,
            style,
            title = if (existing == null) "Add OpenRouter API key" else "Update ${existing.name.ifEmpty { existing.provider }} key",
            subtitle = "Protected by FLAG_SECURE and accessibility redaction.",
            secure = true,
        )
        val keyInput = EditText(context).apply {
            hint = "sk-or-v1-..."
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setTextColor(style.ink)
            setHintTextColor(style.subtle)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = style.bodyFont
            background = style.rounded(style.wall, 14f, style.border, 1f)
            setPadding(style.dp(14), style.dp(12), style.dp(14), style.dp(12))
            setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = style.dp(10)
            }
        }
        val err = TextView(context).apply {
            setTextColor(style.danger)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            visibility = View.GONE
            setPadding(style.dp(4), 0, style.dp(4), style.dp(10))
        }
        sheet.body.addView(keyInput)
        sheet.body.addView(err)
        sheet.body.addView(style.button("Save key", primary = true) {
            val value = keyInput.text.toString().trim()
            if (value.isEmpty()) {
                err.text = "Paste an API key first."
                err.visibility = View.VISIBLE
                return@button
            }
            keyInput.setText("")
            sheet.dismiss()
            onSubmit(value, existing?.id.orEmpty(), existing?.ref.orEmpty())
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        })
        sheet.show()
    }

    fun openAgyCodeSheet(
        context: Context,
        style: TakuAiStyle,
        onSubmit: (code: String) -> Unit,
    ) {
        val sheet = TakuSheet(
            context,
            style,
            title = "Complete Gemini sign-in",
            subtitle = "Paste the authorization code returned by Google sign-in.",
            secure = true,
        )
        val input = EditText(context).apply {
            hint = "Authorization code"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setTextColor(style.ink)
            setHintTextColor(style.subtle)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = style.bodyFont
            background = style.rounded(style.wall, 14f, style.border, 1f)
            setPadding(style.dp(14), style.dp(12), style.dp(14), style.dp(12))
            setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = style.dp(12)
            }
        }
        sheet.body.addView(input)
        sheet.body.addView(style.button("Verify code", primary = true) {
            val code = input.text.toString().trim()
            if (code.isNotEmpty()) {
                input.setText("")
                sheet.dismiss()
                onSubmit(code)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        })
        sheet.show()
    }

    fun openTestJevSheet(
        context: Context,
        style: TakuAiStyle,
        onConfirm: () -> Unit,
    ) {
        val sheet = TakuSheet(
            context,
            style,
            title = "Test Jev decision model",
            subtitle = "Sends a short synthetic prompt through the active Jev model to verify connectivity. Uses a small amount of model quota.",
        )
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        row.addView(style.button("Cancel") { sheet.dismiss() })
        row.addView(View(context).apply { layoutParams = LinearLayout.LayoutParams(style.dp(10), 1) })
        row.addView(style.button("Run test", primary = true) {
            sheet.dismiss()
            onConfirm()
        })
        sheet.body.addView(row)
        sheet.show()
    }

    fun openAppPermissionSheet(
        context: Context,
        style: TakuAiStyle,
        app: ExternalAppPermission,
        allScopes: List<String>,
        onToggleScope: (scope: String, allowed: Boolean) -> Unit,
        onReset: () -> Unit,
    ) {
        val sheet = TakuSheet(
            context,
            style,
            title = app.label,
            subtitle = app.packageName,
        )
        val scopeKeys = if (allScopes.isNotEmpty()) allScopes else app.scopes.keys.toList()
        scopeKeys.forEachIndexed { index, scope ->
            val allowed = app.scopes[scope] == true
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(style.dp(4), style.dp(12), style.dp(4), style.dp(12))
            }
            val labelCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            labelCol.addView(TextView(context).apply {
                text = scope
                setTextColor(style.ink)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = style.mediumFont
            })
            row.addView(labelCol)
            val sw = TakuSwitchView(context, style).apply {
                setChecked(allowed, animate = false)
                onCheckedChanged = { next -> onToggleScope(scope, next) }
            }
            row.addView(sw)
            sheet.body.addView(row)
            if (index < scopeKeys.lastIndex) sheet.body.addView(style.divider())
        }
        sheet.body.addView(style.button("Reset app permissions", destructive = true) {
            sheet.dismiss()
            onReset()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = style.dp(14)
            }
        })
        sheet.show()
    }

    private fun optionRow(
        context: Context,
        style: TakuAiStyle,
        title: String,
        subtitle: String,
        selected: Boolean,
        trailing: String? = null,
        onClick: () -> Unit,
    ): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = style.rounded(
                if (selected) style.accentSoft else style.wall,
                14f,
                if (selected) style.accent else style.border,
                1f,
            )
            setPadding(style.dp(14), style.dp(12), style.dp(14), style.dp(12))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = style.dp(8)
            }
            setOnClickListener { onClick() }
        }
        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(context).apply {
            text = title
            setTextColor(style.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = style.mediumFont
        })
        if (subtitle.isNotEmpty()) {
            textCol.addView(TextView(context).apply {
                text = subtitle
                setTextColor(style.muted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = style.bodyFont
                setPadding(0, style.dp(2), 0, 0)
            })
        }
        row.addView(textCol)
        val badgeText = trailing ?: if (selected) "Active" else ""
        if (badgeText.isNotEmpty()) {
            row.addView(style.pill(
                badgeText,
                if (selected) style.accent else style.card,
                if (selected) Color.WHITE else style.ink,
                if (selected) null else style.border,
                textSizeSp = 11.5f,
                padH = 10,
                padV = 4,
            ))
        }
        return row
    }
}
