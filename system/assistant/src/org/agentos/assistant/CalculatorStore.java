package org.agentos.assistant;

import android.content.Context;
import org.json.JSONObject;

final class CalculatorStore {
    static JSONObject call(Context context, String method, JSONObject input) throws Exception {
        CalculatorLogic.validate(method, P3AppStatus.fields(input));
        if (method.equals("status")) {
            JSONObject app = P3AppStatus.read(context, "com.android.calculator2");
            return new JSONObject().put("calculatorAppInstalled", app.get("installed")).put("calculatorPackage", app.get("packageName"))
                    .put("calculatorVersionName", app.get("versionName")).put("calculatorVersionCode", app.get("versionCode"))
                    .put("systemHistoryAvailable", false).put("systemHistoryReason", CalculatorLogic.HISTORY_REASON);
        }
        CalculatorLogic.Result result = CalculatorLogic.evaluate(input.getString("expression"), input.optString("angleUnit", "rad"), input.optInt("precision", 12));
        return new JSONObject().put("expression", result.expression()).put("normalizedExpression", result.normalizedExpression())
                .put("result", result.result()).put("numericValue", result.numericValue()).put("angleUnit", result.angleUnit()).put("exact", result.exact());
    }
    private CalculatorStore() {}
}
