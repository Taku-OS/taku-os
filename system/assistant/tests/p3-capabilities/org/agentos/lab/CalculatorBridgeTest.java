package org.agentos.lab;

import org.json.JSONObject;
import static org.agentos.lab.P3BridgeTestSupport.*;

public final class CalculatorBridgeTest {
    public static void main(String[] args)throws Exception{
        for(String action:new String[]{"evaluate","status"}){
            JSONObject input=new JSONObject().put("action",action);if(action.equals("evaluate"))input.put("expression","0.1+0.2");
            reply(new JSONObject().put("result","0.3"));
            check(CalculatorBridge.observation(input),"Both actions allowed readOnly");
            check(CalculatorBridge.control(input).getString("result").equals("0.3"),"Actual result preserved");route("calculator",action);
            check(input.has("action")&&!new JSONObject(MemoryBridge.command[9]).has("action"),"Snapshot input unchanged");
        }
        check(!CalculatorBridge.observation(null)&&!CalculatorBridge.observation(new JSONObject().put("action","unknown")),"Unknown is not read");
        for(Object expression:new Object[]{""," ",42,"1".repeat(501)})fail("INVALID_EXPRESSION",()->CalculatorBridge.control(new JSONObject().put("action","evaluate").put("expression",expression)));
        for(Object precision:new Object[]{0,16,"12",12.0,Long.MAX_VALUE})fail("INVALID_PRECISION",()->CalculatorBridge.control(new JSONObject().put("action","evaluate").put("expression","1").put("precision",precision)));
        fail("INVALID_ANGLE_UNIT",()->CalculatorBridge.control(new JSONObject().put("action","evaluate").put("expression","1").put("angleUnit","grad")));
        fail("INVALID_ARGUMENT",()->CalculatorBridge.control(new JSONObject().put("action","status").put("expression","1")));
        fail("INVALID_ARGUMENT",()->CalculatorBridge.control(new JSONObject().put("action","evaluate").put("expression","1").put("confirmation",true)));
        fail("CALCULATOR_ACTION_UNSUPPORTED",()->CalculatorBridge.control(new JSONObject().put("action","history")));
        JSONObject schema=CalculatorBridge.definition().getJSONObject("inputSchema");check(!schema.getBoolean("additionalProperties")&&schema.getJSONObject("properties").getJSONObject("precision").getInt("maximum")==15,"Schema bounds");
        for(String alias:new String[]{"calculator","taku_phone.calculator","taku_phone/calculator","taku_phone__calculator"})check(OffDevicePolicy.contained(alias),"Contained read aliases");
        System.out.println("CalculatorBridgeTest: "+checks+" checks passed");
    }
}
