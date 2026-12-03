// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

/** Local drafts only. Selecting a preset never contacts the model. */
public final class RealtimeEffectPreset {
    public static final class Example {
        public final String label, prompt;
        private Example(String label, String prompt) { this.label = label; this.prompt = prompt; }
    }
    public final String id, label, hint, description, referenceHint;
    public final boolean experimental;
    public final Example[] examples;
    private final String defaultPrompt, referencePrompt, scope;

    private RealtimeEffectPreset(String id, String label, String hint, String description,
            String referenceHint, boolean experimental, String defaultPrompt,
            String referencePrompt, String scope, Example... examples) {
        this.id = id; this.label = label; this.hint = hint; this.description = description;
        this.referenceHint = referenceHint; this.experimental = experimental;
        this.defaultPrompt = defaultPrompt; this.referencePrompt = referencePrompt;
        this.scope = scope; this.examples = examples;
    }

    public static final RealtimeEffectPreset OUTFIT = new RealtimeEffectPreset(
            "outfit", "换装", "例如：深蓝色运动外套，白色滚边", "替换衣服，跟随实时动作。",
            "可选：上传想穿的衣服，尽量与当前人物构图一致。", false,
            "Change the person's top to a plain white button-up shirt.",
            "Use the reference image as the garment reference for the person's top.",
            "Change only the clothing. Preserve the person's exact live body and hand movements, face, camera framing and background. Do not expand a half-body shot into a full-body shot.",
            example("深蓝运动外套", "Change the person's top to a navy sports jacket with white piping."),
            example("正式会议", "Change the person's top to a fitted dark gray suit jacket over a white shirt."));
    public static final RealtimeEffectPreset ACCESSORIES = new RealtimeEffectPreset(
            "accessories", "配饰试戴", "例如：戴一顶黑色棒球帽", "给画面中的人物添加帽子、眼镜等配饰。",
            "可选：上传要试戴的配饰，描述戴在什么位置。", false,
            "Put a black baseball cap on the person's head.",
            "Add the accessory shown in the reference image to the person. Use its natural wearing position unless a different placement is requested.",
            "Change only the requested accessories. Keep them aligned with the person's live movements. Preserve the person's face, clothing, body, camera framing and background.",
            example("棒球帽", "Put a black baseball cap on the person's head."),
            example("圆框眼镜", "Put thin round silver glasses on the person's face."));
    public static final RealtimeEffectPreset CHARACTER = new RealtimeEffectPreset(
            "character", "角色替换", "例如：变成银色机器人，跟随我的动作", "实验效果，实际表现待验证。替换人物形象，跟随动作与表情。",
            "可选：上传目标角色的清晰图片，尽量与当前构图一致。", true,
            "Transform the person into a friendly silver robot character.",
            "Use the reference image as the target character's appearance.",
            "Replace the person's appearance with the requested character. Follow the person's live pose, hand movements and facial expressions. Preserve camera framing and background; do not expand the shot.",
            example("银色机器人", "Transform the person into a friendly silver robot character."),
            example("卡通宇航员", "Transform the person into a colorful cartoon astronaut with an open helmet and visible face."));
    public static final RealtimeEffectPreset PRODUCT = new RealtimeEffectPreset(
            "product", "商品 / 物体", "例如：把桌上的饮料罐换成红色汽水罐", "实验效果，实际表现待验证。添加商品或替换指定物体。",
            "可选：上传商品或物体图片，并描述目标物体与摆放位置。", true,
            "Replace the drink can on the table with a plain red soda can.",
            "Insert or replace the requested object using the reference image as its appearance. If no placement is specified, replace the object on the table.",
            "Edit only the requested object and its immediate contact area. Match the live scene's perspective, lighting and occlusion. Preserve people, their clothing and movements, camera framing and unrelated background objects.",
            example("替换饮料罐", "Replace the drink can on the table with a plain red soda can."),
            example("桌上放商品", "Place a small white perfume bottle on the table in front of the person."));
    public static final RealtimeEffectPreset INTERIOR = new RealtimeEffectPreset(
            "interior", "家具 / 室内", "例如：把房间里的沙发换成米色布艺沙发", "实验效果，实际表现待验证。添加家具或修改室内布置。",
            "可选：上传家具或室内布置参考图，描述要改的位置。", true,
            "Replace the sofa in the room with a beige fabric sofa.",
            "Apply the reference image to the requested furniture or interior area. If no target is specified, replace the existing room furniture with furniture from the reference image.",
            "Modify only the requested furniture or interior area. Keep the room's perspective and match lighting and occlusion. Preserve people, their live movements, camera framing and unrelated objects.",
            example("米色沙发", "Replace the sofa in the room with a beige fabric sofa."),
            example("角落加书架", "Add a light oak bookshelf in the empty corner of the room."));
    public static final RealtimeEffectPreset ENVIRONMENT = new RealtimeEffectPreset(
            "environment", "环境变换", "例如：把周围环境变成晴天海滩", "实验效果，实际表现待验证。改变背景场景与环境氛围。",
            "可选：上传目标场景参考图；人物以实时相机画面为准。", true,
            "Transform the surrounding environment into a sunny tropical beach.",
            "Use the reference image for the target environment and atmosphere.",
            "Change the surrounding environment as requested. Preserve foreground people, their faces, clothing and exact live body and hand movements. Keep camera framing and coherent perspective and lighting.",
            example("晴天海滩", "Transform the surrounding environment into a sunny tropical beach."),
            example("夜晚城市", "Transform the surrounding environment into a softly lit city rooftop at night."));

    /** Dedicated voice-cosplay route; keep existing clothing and character selectors unchanged. */
    public static final RealtimeEffectPreset COSPLAY = new RealtimeEffectPreset(
            "cosplay", "Cosplay", "Try the outfit from TikTok", "Try the clothing and accessories while keeping your face and hair.",
            "Use the outfit, cape, hat and jewelry as references; keep your own face and hairstyle.", true,
            "Dress the live person in a fantasy costume with a cape, hat and necklace, keeping their own face and hair.",
            "Use the reference image only for clothing and worn accessories. Transfer the reference outfit, cape, hat, necklace, jewelry and other worn accessories to the live person.",
            "Change only the clothing and accessories present in the reference. Preserve the live person's exact facial identity, facial features, skin tone, facial expressions, hairstyle, hair color, hair length, body proportions, and exact live body and hand movements. Do not copy the reference person's face, hair, pose, body, framing, or setting. Let the clothing and accessories follow the live person's motion with coherent occlusion; hats may naturally cover the unchanged live hair. Preserve camera framing, shot size, lighting, and background. Do not expand a half-body shot into a full-body shot. Do not add costume parts that are absent from the reference.",
            example("Outfit and accessories", "Transfer the reference clothing and accessories, keeping my own face and hair."),
            example("Cape and jewelry", "Include the reference cape and necklace, following my live movements."));

    private static final RealtimeEffectPreset[] ALL = {OUTFIT, ACCESSORIES, CHARACTER, PRODUCT, INTERIOR, ENVIRONMENT};
    public static RealtimeEffectPreset[] all() { return ALL.clone(); }
    public static RealtimeEffectPreset byId(String id) {
        if (COSPLAY.id.equals(id)) return COSPLAY;
        for (RealtimeEffectPreset value : ALL) if (value.id.equals(id)) return value;
        return OUTFIT;
    }
    public String buildPrompt(String input, boolean hasReference) {
        String custom = input == null ? "" : input.trim();
        String request = custom.isEmpty() ? (hasReference ? referencePrompt : defaultPrompt) : custom;
        if (hasReference && !custom.isEmpty()) request += "\n" + referencePrompt;
        return request + "\n" + scope;
    }
    private static Example example(String label, String prompt) { return new Example(label, prompt); }
}
