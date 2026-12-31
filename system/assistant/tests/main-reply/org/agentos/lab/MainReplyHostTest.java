package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Exercises the production parser and the same ordered projection consumed by the phone. */
public final class MainReplyHostTest {
    private static int assertions;
    private static final String THREAD="10000000-0000-0000-0000-000000000001";
    private static final String TURN="20000000-0000-0000-0000-000000000001";
    private static void check(boolean value,String message) { assertions++;if(!value)throw new AssertionError(message); }
    private static JSONObject json(String value) {return new JSONObject(value);}
    private static String line(String value) {return value+"\n";}
    private static String begin() {return line(new JSONObject().put("n",1).put("type","begin").put("catalogVersion",MainReplyStream.CATALOG_VERSION).put("mode","card").toString());}
    private static final String BLOCK="{\"n\":2,\"type\":\"block\",\"id\":\"forecast\",\"kind\":\"collection\",\"title\":\"Forecast\",\"pending\":[\"items\"]}";
    private static final String ROOT="{\"n\":3,\"type\":\"element\",\"id\":\"root\",\"parent\":null,\"component\":\"Card\",\"props\":{}}";
    private static final String COLLECTION="{\"n\":4,\"type\":\"element\",\"id\":\"forecast-view\",\"parent\":\"root\",\"component\":\"Collection\",\"props\":{\"title\":{\"$state\":\"/data/blocksById/forecast/title\"},\"items\":{\"$state\":\"/data/blocksById/forecast/items\"}}}";
    private static final String MONDAY="{\"n\":5,\"type\":\"item\",\"blockId\":\"forecast\",\"id\":\"monday\",\"label\":\"Monday 中文\",\"detail\":\"Known now\",\"value\":{\"type\":\"number\",\"value\":0,\"unit\":\"C\"},\"pending\":[\"detail\"]}";
    private static String prefix() {return "@taku.reply/1\n"+begin()+line(BLOCK)+line(ROOT)+line(COLLECTION)+line(MONDAY);}
    private static String done(int n) {return line("{\"n\":"+n+",\"type\":\"done\"}");}
    private static MainReplyStream stream() {return new MainReplyStream(THREAD,TURN,0,"a".repeat(64));}
    private static JSONObject request(MainReplyStream stream) {return stream.snapshot().getJSONObject("card").getJSONObject("request");}
    private static JSONObject firstBlock(MainReplyStream stream) {return request(stream).getJSONArray("blocks").getJSONObject(0);}
    private static String phase(MainReplyStream stream) {return stream.snapshot().getJSONObject("lifecycle").getString("phase");}
    private static String code(MainReplyStream stream) {return stream.snapshot().getJSONObject("lifecycle").getString("code");}

    private static void incremental() {
        MainReplyStream stream=stream();
        stream.push("@taku.reply/1\n"+begin()+line(BLOCK)+line(ROOT));
        check(request(stream).getJSONArray("blocks").length()==1&&!stream.snapshot().getJSONObject("card").has("view"),"A saved layout record leaves the block and adds no layout");
        stream.push(line(COLLECTION)+line(MONDAY));
        JSONObject before=stream.snapshot();
        check(phase(stream).equals("streaming") && before.getJSONObject("card")!=null,"Rows publish before done");
        check(before.getString("readableText").equals("Forecast\nMonday 中文\nKnown now\n0 C"),"Readable projection preserves zero and Unicode from semantic data");
        stream.push("{\"n\":6,\"type\":\"item\",\"blockId\":\"forecast\",\"id\":\"tuesday\",\"label\":\"Tue");
        check(stream.snapshot().getInt("revision")==before.getInt("revision"),"Incomplete lines do not publish revisions");
        stream.push("sday\"}\n");
        check(firstBlock(stream).getJSONArray("items").length()==2,"Later rows append to the same collection");
        check(stream.snapshot().getString("id").equals(before.getString("id")),"The card identity survives growing content");
        stream.push(line("{\"n\":7,\"type\":\"block\",\"id\":\"forecast\",\"items\":[]}"));
        check(firstBlock(stream).getJSONArray("items").length()==2,"Omitted or empty updates do not discard accepted rows");
        stream.push(done(8));
        check(phase(stream).equals("sealed"),"Protocol done is not native execution completion");
        check(firstBlock(stream).getJSONArray("items").length()==2,"Done retains every known row");
        stream.finish("completed");
        check(phase(stream).equals("completed"),"Successful native completion admits the sealed card");
        before.put("readableText","caller mutation");
        check(!stream.snapshot().getString("readableText").equals("caller mutation"),"Caller mutation does not corrupt canonical state");
    }

    private static void segmentation() {
        String wire=prefix()+done(6);
        for(int split=0;split<=wire.length();split++) {
            MainReplyStream stream=stream();stream.push(wire.substring(0,split));stream.push(wire.substring(split));stream.finish("completed");
            check(phase(stream).equals("completed"),"Every UTF-16 split accepts the same complete reply at "+split);
            check(stream.snapshot().getString("readableText").equals("Forecast\nMonday 中文\nKnown now\n0 C"),"Chunking cannot alter readable facts");
        }
        MainReplyStream stream=stream();for(int i=0;i<wire.length();i++)stream.push(wire.substring(i,i+1));stream.finish("completed");
        check(phase(stream).equals("completed"),"One-character delivery is a valid production stream");
    }

    private static void missingBegin() {
        String header="@taku.reply/1\n", preset=presetRecord(1,"answer","flight",FLIGHT,DETAIL);
        MainReplyStream flight=stream();
        for(char c:(header+preset).toCharArray())flight.push(String.valueOf(c));
        check(phase(flight).equals("streaming")&&request(flight).getString("mode").equals("card"),"A first preset can open a card without begin");
        int revision=flight.snapshotRevision();
        flight.push(preset);
        check(flight.snapshotRevision()==revision,"Replaying the first preset preserves its wire sequence");
        flight.push(done(2));flight.finish("completed");
        check(phase(flight).equals("completed")&&flight.snapshot().getJSONObject("card").similar(presetReply("flight",FLIGHT,DETAIL).snapshot().getJSONObject("card")),
            "Omitting begin produces the same preset, data and actions");

        String block=line("{\"n\":1,\"type\":\"block\",\"id\":\"answer\",\"kind\":\"text\",\"text\":\"First\"}");
        MainReplyStream prose=stream();
        prose.push(header+block+line("{\"n\":2,\"type\":\"block\",\"id\":\"answer\",\"text\":\"Updated\"}")+done(3).trim());
        prose.finish("completed");
        check(phase(prose).equals("completed")&&prose.snapshot().getString("readableText").equals("Updated"),
            "A first block still accepts updates");
        MainReplyStream late=stream();late.push(header+block+line(json(begin()).put("n",2).toString()));
        check(code(late).equals("INVALID_REPLY_RECORD")&&firstBlock(late).getString("text").equals("First"),"An implicit start cannot be reopened");
        MainReplyStream conflict=stream();conflict.push(header+block+block.replace("First","Conflict"));
        check(code(conflict).equals("RECORD_SEQUENCE_CONFLICT")&&conflict.snapshot().getString("readableText").equals("First"),"Conflicting first records cannot replace a card");
        MainReplyStream unfinished=stream();unfinished.push(header+block);unfinished.finish("completed");
        check(code(unfinished).equals("INCOMPLETE_REPLY"),"Implicit starts still need done");
    }

    private static void readableFallback() throws Exception {
        String header="@taku.reply/1\n", text="预计 15:30 到达。\nPlatform 2";
        String broken=line(new JSONObject().put("n",1).put("type","preset").put("id","arrival").put("preset","flight")
            .put("text",text).put("actions",new JSONArray(DETAIL)).toString()); // missing data
        MainReplyStream rejected=stream();rejected.push(header+broken+done(2));rejected.finish("completed");
        check(phase(rejected).equals("failed")&&code(rejected).equals("INVALID_REPLY_RECORD")&&rejected.snapshot().isNull("card"),
            "A rejected preset has no card or action authority");
        check(rejected.snapshot().getString("readableText").equals(text),"Only the rejected preset's visible text survives");
        check(rejected.snapshot().getJSONObject("lifecycle").getString("detail").startsWith("record 1 (preset): "),
            "Recovering readable text preserves the validation failure detail");

        MainReplyStream titled=stream();
        titled.push(header+line(json(begin()).put("title","Arrival").toString())+"{\"n\":2,\"type\":\"block\",\"kind\":\"text\",\"text\":\"On time\"}");
        titled.finish("completed");
        check(phase(titled).equals("failed")&&titled.snapshot().getString("readableText").equals("Arrival\nOn time"),"A bad block preserves the accepted title and readable body");
        MainReplyStream partial=stream();partial.push(prefix());JSONObject before=partial.snapshot();
        partial.push(line("{\"n\":6,\"type\":\"block\",\"text\":\"Untrusted update\"}"));
        check(phase(partial).equals("failed")&&partial.snapshot().getString("readableText").equals(before.getString("readableText")),
            "An invalid update never adds to an existing card");

        for(String wire:new String[]{
            broken, "@taku.reply/2\n"+broken, header+line(json(broken).put("n",2).toString()),
            header+done(1), header+line(json(ROOT).put("n",1).toString()), header+line(json(MONDAY).put("n",1).toString()),
            header+line(json(begin()).put("catalogVersion","unsupported").toString())+broken,
            header+line("{\"n\":1,\"type\":\"action\",\"text\":\"Hidden\"}"),
            header+line("{\"n\":1,\"type\":\"card\",\"title\":\"Hidden\"}"),
            header+line("{\"n\":1,\"type\":\"block\",\"text\":\"One\",\"text\":\"Two\"}"),
            header+line("{\"n\":1,\"type\":\"block\",\"text\":{\"text\":\"Hidden\"}}"),
            header+line(json(presetRecord(1,"answer","flight",FLIGHT,null)).put("text",new JSONObject().put("text","Hidden")).toString()),
            header+line("{\"n\":1,\"type\":\"preset\",\"data\":{\"text\":\"Hidden\"}}"),
            header+line("{\"n\":1,\"type\":\"preset\",\"text\":\"@taku.reply/1\\n{}\"}"),
            header+line(json(broken).put("text","{\"type\":\"begin\",\"catalogVersion\":\"taku-chat-feed-1\",\"mode\":\"card\"}").toString()),
            header+line("{\"n\":1,\"type\":\"block\",\"text\":\"Unfinished")
        }) {
            MainReplyStream invalid=stream();invalid.push(wire);invalid.finish("completed");
            check(phase(invalid).equals("failed")&&invalid.snapshot().getString("readableText").isEmpty(),"No text recovery from invalid framing, sequence, JSON or hidden fields: "+wire);
        }
        for(String marker:new String[]{"taku-menu-app:org.agentos.localapp.menu.m"+"a".repeat(32),
                "taku-figurine-app:org.agentos.localapp.figurine.f"+"b".repeat(32),"taku-web-app:demo@"+"c".repeat(64)}) {
            MainReplyStream receipt=stream();
            receipt.push(header+line(json(broken).put("text","Answer\n"+marker).toString()));
            check(receipt.snapshot().getString("readableText").equals("Answer"),"Fallback text cannot mint an app receipt");
        }
        String longText="长".repeat(1001);
        MainReplyStream oversized=stream();
        oversized.push(header+line(json(presetRecord(1,"answer","flight",FLIGHT,null)).put("text",longText).toString()));
        check(phase(oversized).equals("failed")&&oversized.snapshot().isNull("card")&&oversized.snapshot().getString("readableText").equals(longText),
            "A complete line too long for the card text field still has a bounded prose fallback");
        MainReplyStream overLimit=stream();
        overLimit.push(header+line(json(broken).put("text","x".repeat(16384)).toString()));
        check(code(overLimit).equals("REPLY_LIMIT_EXCEEDED")&&overLimit.snapshot().getString("readableText").isEmpty(),"No recovery beyond the line limit");

        reset();
        AgentViews.save(thread(turn("completed",user("user","Arrival"),answer("answer",header+broken+done(2)))));
        AgentViews.prepareReply(THREAD,true);
        JSONObject reply=currentReply();
        check(reply.isNull("card")&&AgentViews.readableTurn(THREAD,TURN).equals(text),"Native readers see the same fallback as the chat");
        JSONObject item=AgentViews.snapshot(THREAD).getJSONArray("turns").getJSONObject(0).getJSONArray("items").getJSONObject(1);
        check(item.getString("text").equals(text)&&item.getString("replyId").equals(reply.getString("id")),"The chat carrier receives prose without protocol or action data");
        reset();
    }

    private static void checkRecoveredBlock(String text,String expected) {
        MainReplyStream rejected=stream();
        JSONObject block=new JSONObject().put("n",1).put("type","block").put("kind","text").put("text",text); // missing id
        rejected.push("@taku.reply/1\n"+line(block.toString()));
        rejected.finish("completed");
        JSONObject reply=rejected.snapshot();
        check(phase(rejected).equals("failed")&&reply.isNull("card"),"Recovering prose cannot admit a rejected block");
        check(reply.getString("readableText").equals(expected),"Unexpected fallback for "+text+": "+reply.getString("readableText"));
    }

    private static void recoveredProseAndDiagnostics() {
        String header="@taku.reply/1\n";
        String done="{\"n\":2,\"type\":\"done\"}";
        String body="明天 9:00 开会。", tail="会议室 3";
        String action="{\n\"n\":2,\n\"type\":\"action\",\n\"reply\":\"discarded } action body\",\n";
        String embedded=header+"{\"type\":\"block\",\"text\":\"inner\"}\n{\"type\":\"done\"}";
        for(String hidden:new String[]{done,done.replace("2","0"),done.replace("2","\"2\""),
                done.replace("type","ty\\u0070e"),done.replace(",",",\n"),"@taku.reply/1\n"+done,
                action+"}",header+action+"}",embedded,
                "{\"type\":\"action\",\"id\":\"next\",\"label\":\"Next\",\"reply\":\"discarded action body\",\"style\":\"primary\"}"}) {
            checkRecoveredBlock(body+"\n"+hidden+"\n"+tail,body+"\n"+tail);
        }
        String item="{\"type\":\"item\",\"name\":\"Tea\"}";
        checkRecoveredBlock(body+"\n"+embedded+"\n"+item,body+"\n"+item);
        checkRecoveredBlock(body+"\n"+header+"{\"type\":\"block\"}\n"+tail+"\n"+item,body+"\n"+tail+"\n"+item);
        String webReceipt="taku-web-app:demo@"+"c".repeat(64);
        for(String visible:new String[]{"{\"n\":2,\"rows\":[{\"type\":\"item\",\"name\":\"Tea\"}]}",
                "{\"type\":\"item\",\"data\":{\"n\":2}}","@taku.reply/1 是格式标记。\n{\"time\":9}",
                "taku-web-app:demo 是项目名。","taku-menu-app:demo 是示例。",webReceipt}) {
            String text=body+"\n"+visible+"\n"+tail;
            checkRecoveredBlock(text,text);
        }
        checkRecoveredBlock(body+"\ntaku-web-app:demo 是项目名。",body+"\ntaku-web-app:demo 是项目名。");
        checkRecoveredBlock(body+"\n"+webReceipt+" 是回执示例。",body+"\n"+webReceipt+" 是回执示例。");
        checkRecoveredBlock(body+"\n"+webReceipt+"  \n"+done,body);
        checkRecoveredBlock(body+"\n"+webReceipt+"\ntaku-menu-app:org.agentos.localapp.menu.m"+"d".repeat(32),body);
        MainReplyStream truncated=stream();
        truncated.push(header+line(new JSONObject().put("n",1).put("type","block").put("text",body+"\n"+action).toString()));
        check(truncated.snapshot().getString("readableText").equals(body),"A truncated multiline action stays out of the answer");
        String explanation="这里的 @taku.reply/1 是格式标记。\n示例 {\"time\":9}\ntaku-web-app: an example tag";
        MainReplyStream inline=stream();
        inline.push(header+line(new JSONObject().put("n",1).put("type","block").put("text",explanation+"\n"+body+done).toString()));
        check(inline.snapshot().getString("readableText").equals(explanation+"\n"+body),
            "An inline record is removed without losing documentation or ordinary JSON");

        String privateValue="discarded action body";
        JSONObject preset=json(presetRecord(1,"answer","flight",FLIGHT,null)).put("text",body);
        for(Object bad:new Object[]{privateValue, new JSONObject().put("id","show").put("reply",privateValue)}) {
            MainReplyStream invalid=stream();
            invalid.push(header+line(preset.put("actions",new JSONArray().put(bad)).toString()));
            JSONObject snapshot=invalid.snapshot();
            check(snapshot.isNull("card")&&snapshot.getString("readableText").equals(body)&&!snapshot.toString().contains(privateValue),
                "Diagnostics never quote rejected actions");
            check(snapshot.getJSONObject("lifecycle").getString("detail").contains("actions[0]"),
                "The diagnostic identifies the rejected action");
        }
        MainReplyStream unknown=stream();
        unknown.push(header+line(new JSONObject().put("n",1).put("type",privateValue).toString()));
        check(!unknown.snapshot().toString().contains(privateValue),"An unrecognized record type is not a public field name");
    }

    private static void completedReplyPreview() throws Exception {
        String wire="@taku.reply/1\n"+line(json(begin()).put("title","Arrival").toString())
            +"{\"n\":2,\"type\":\"block\",\"kind\":\"text\",\"text\":\"On time\"}";
        for(boolean terminalOnly:new boolean[]{false,true}) {
            reset();
            AgentViews.save(thread(turn("inProgress",user("user","ETA?"))));
            AgentViews.prepareReply(THREAD,true);
            if(!terminalOnly) {
                event("item/completed",new JSONObject().put("turnId",TURN).put("item",answer("answer",wire)));
                check("Arrival".equals(AgentViews.readableTurn(THREAD,TURN)),"The final record is pending until completion");
            }
            event("turn/completed",new JSONObject().put("turn",turn("completed",answer("answer",wire))));
            String chat=AgentViews.readableTurn(THREAD,TURN);
            check("Arrival\nOn time".equals(chat),"Completion recovers the last record without a newline");
            check(chat.equals(ThreadActivity.fields(THREAD,new JSONObject()).optString("lastReplyText")),
                "The list uses the completed chat reply, including terminal-only items: "+terminalOnly);
        }
        reset();
    }

    private static void rejectedRecords() {
        String[] invalid={
            "{\"n\":6,\"type\":\"card\",\"title\":\"one\",\"title\":\"two\"}",
            "{\"n\":6,\"type\":\"card\",\"title\":\"one\",\"\\u0074itle\":\"two\"}",
            "{'n':6,'type':'done'}",
            "{\"n\":6,\"type\":\"card\",\"title\":\"one\",}",
            "{\"n\":6,\"type\":\"card\",\"title\":\"one\",\"capability\":\"invented\"}",
            "{\"n\":6,\"type\":\"action\",\"id\":\"go\",\"label\":\"Go\",\"reply\":\"Go\",\"style\":\"primary\",\"actionRef\":\"forged\"}",
            "{\"n\":6,\"type\":\"block\",\"id\":\"forecast\",\"kind\":\"text\"}",
            "{\"n\":6,\"type\":\"block\",\"id\":\"input\",\"kind\":\"input\",\"value\":{\"type\":\"number\",\"value\":3},\"config\":{\"editor\":\"range\"}}"
        };
        for(String record:invalid) {
            MainReplyStream stream=stream();stream.push(prefix());String known=stream.snapshot().getString("readableText");stream.push(line(record));
            check(phase(stream).equals("failed"),"Invalid record fails explicitly: "+record);
            check(stream.snapshot().getString("readableText").equals(known),"Failure retains the last accepted prefix");
            stream.finish("completed");check(phase(stream).equals("failed"),"Real execution success cannot repair malformed presentation");
        }
        MainReplyStream duplicate=stream();duplicate.push(prefix());int revision=duplicate.snapshot().getInt("revision");duplicate.push(line(MONDAY));
        check(duplicate.snapshot().getInt("revision")==revision,"Identical sequence replay is a no-op");
        duplicate.push(line(MONDAY.replace("Known now","conflict")));check(code(duplicate).equals("RECORD_SEQUENCE_CONFLICT"),"Conflicting sequence replay fails");
        MainReplyStream gap=stream();gap.push(prefix());gap.push(done(7));check(code(gap).equals("RECORD_SEQUENCE_CONFLICT"),"Sequence gaps cannot skip validation");
        MainReplyStream after=stream();after.push(prefix()+done(6)+line("{\"n\":7,\"type\":\"card\",\"title\":\"late\"}"));
        check(phase(after).equals("failed"),"Records after done fail instead of extending the sealed card");
        MainReplyStream truncated=stream();truncated.push(prefix()+"{\"n\":6,\"type\":");truncated.finish("completed");
        check(phase(truncated).equals("failed")&&firstBlock(truncated).getJSONArray("items").length()==1,"Truncation retains useful content without success");
        MainReplyStream missingDone=stream();missingDone.push(prefix());missingDone.finish("completed");check(code(missingDone).equals("INCOMPLETE_REPLY"),"Native completion requires protocol done");
        for(String status:new String[]{"failed","interrupted"}) {
            MainReplyStream stream=stream();stream.push(prefix()+done(6));stream.finish(status);
            check(phase(stream).equals(status),"Sealed reply follows actual native terminal status "+status);
        }
        for(String header:new String[]{"@taku.reply/2\n"," @taku.reply/1\n","@taku.reply/1\r\n"}) {
            MainReplyStream stream=stream();stream.push(header);check(stream.isFramed()&&phase(stream).equals("failed"),"Recognizable invalid framing cannot become prose");
        }
        for(String wire:new String[]{begin(),"```json\n@taku.reply/1\n"+begin(),"```json\n"+begin()+"```\n","{\"n\":1,\"type\":\"begin\",\"catalogVersion\":\"unfinished"}) {
            MainReplyStream framed=stream();for(int i=0;i<wire.length();i++)framed.push(wire.substring(i,i+1));framed.finish("completed");
            check(framed.isFramed()&&phase(framed).equals("failed")&&framed.snapshot().getString("readableText").isEmpty(),"Headerless or fenced primary records are quarantined without wire leakage");
        }
        for(String wire:new String[]{"{\"n\":1,\"type\":\"invoice\",\"total\":12}","{\"request\":{\"n\":1,\"type\":\"block\"}}","```json\n{\"answer\":42}\n```"}) {
            MainReplyStream ordinary=stream();ordinary.push(wire);ordinary.finish("completed");
            check(ordinary.isPlain()&&ordinary.snapshot()==null,"User-requested unrelated JSON remains ordinary content");
        }
        MainReplyStream plain=stream();plain.push("Normal prose");plain.finish("completed");check(plain.isPlain()&&plain.snapshot()==null,"Unframed prose remains plain without formatting");
        MainReplyStream limit=stream();limit.push(prefix());limit.push("x".repeat(16385));check(code(limit).equals("REPLY_LIMIT_EXCEEDED"),"Line limit fails while retaining accepted content");
        MainReplyStream numeric=stream();numeric.push("@taku.reply/1\n"+begin()+line("{\"n\":2,\"type\":\"block\",\"id\":\"x\",\"kind\":\"metric\",\"value\":{\"type\":\"number\",\"value\":1e999999999}}"));
        check(phase(numeric).equals("failed"),"Nonfinite exponent cannot allocate an expanded canonical number");
    }

    private static void typedAndSchema() throws Exception {
        MainReplyStream stream=stream();stream.push("@taku.reply/1\n"+begin()+line("{\"n\":2,\"type\":\"block\",\"id\":\"balance\",\"kind\":\"metric\",\"title\":\"Balance\",\"value\":{\"type\":\"money\",\"value\":\"123456789012345678901\",\"currency\":\"USD\",\"scale\":2}}")
            +line(ROOT)+line("{\"n\":4,\"type\":\"element\",\"id\":\"balance-view\",\"parent\":\"root\",\"component\":\"Metric\",\"props\":{\"title\":{\"$state\":\"/data/blocksById/balance/title\"},\"value\":{\"$state\":\"/data/blocksById/balance/value\"}}}")+done(5));stream.finish("completed");
        check(stream.snapshot().getString("readableText").equals("Balance\n1234567890123456789.01 USD"),"Money uses exact minor units beyond IEEE precision");
        MainReplyStream unknown=stream();unknown.push("@taku.reply/1\n"+begin()+line("{\"n\":2,\"type\":\"block\",\"id\":\"forecast\",\"kind\":\"metric\",\"title\":\"Unknown\",\"value\":{\"type\":\"number\",\"value\":null}}")+line(ROOT)
            +line("{\"n\":4,\"type\":\"element\",\"id\":\"value\",\"parent\":\"root\",\"component\":\"Metric\",\"props\":{\"title\":{\"$state\":\"/data/blocksById/forecast/title\"},\"value\":{\"$state\":\"/data/blocksById/forecast/value\"}}}"));
        check(unknown.snapshot().getString("readableText").equals("Unknown"),"Typed null is never projected as a fact or zero");
        UiCardRequest.validateSchema(new JSONObject().put("anything",new JSONArray().put(false)),new JSONObject());
        UiCardRequest.validateSchema(0.5,json("{\"type\":\"number\",\"exclusiveMinimum\":0}"));
        boolean rejected=false;try{UiCardRequest.validateSchema(0,json("{\"type\":\"number\",\"exclusiveMinimum\":0}"));}catch(IllegalArgumentException expected){rejected=true;}
        check(rejected,"exclusiveMinimum rejects zero");
        rejected=false;try{UiCardRequest.validateSchema("ok",json("{\"type\":\"string\",\"format\":\"invented\"}"));}catch(IllegalArgumentException expected){rejected=true;}
        check(rejected,"Unknown schema constructs cannot silently weaken admission");
    }

    private static void actionsAndBounds() {
        MainReplyStream action=stream();action.push(prefix()
            +line("{\"n\":6,\"type\":\"action\",\"id\":\"more\",\"label\":\"More details\",\"reply\":\"Show more details\",\"style\":\"secondary\"}")
            +line("{\"n\":7,\"type\":\"element\",\"id\":\"more-button\",\"parent\":\"root\",\"component\":\"Button\",\"props\":{\"label\":{\"$state\":\"/data/actionsById/more/label\"},\"disabled\":{\"$state\":\"/data/actionsById/more/disabled\"}},\"on\":{\"press\":{\"action\":\"reply\",\"params\":{\"actionId\":\"more\",\"text\":{\"$state\":\"/data/actionsById/more/reply\"}}}}}")+done(8));
        check(phase(action).equals("sealed"),"A saved button leaves the declared action");
        check(!request(action).getJSONArray("actions").getJSONObject(0).has("actionRef"),"The main model never mints action execution authority");
        MainReplyStream source=stream();source.push(prefix());source.push("x".repeat(262144));
        check(code(source).equals("REPLY_LIMIT_EXCEEDED")&&firstBlock(source).getJSONArray("items").length()==1,"Source limit fails explicitly without truncating known facts");
        MainReplyStream items=stream();items.push(prefix());
        for(int i=0;i<20;i++)items.push(line(new JSONObject().put("n",i+6).put("type","item").put("blockId","forecast").put("id","row-"+i).put("label","Row "+i).toString()));
        check(code(items).equals("REPLY_LIMIT_EXCEEDED")&&firstBlock(items).getJSONArray("items").length()==20,"Item bound retains all twenty admitted rows");
    }

    private static JSONObject user(String id,String text) {return new JSONObject().put("id",id).put("type","userMessage").put("content",new JSONArray().put(new JSONObject().put("type","text").put("text",text)));}
    private static JSONObject answer(String id,String text) {return new JSONObject().put("id",id).put("type","agentMessage").put("phase",JSONObject.NULL).put("text",text);}
    private static JSONObject turn(String status,JSONObject... items) {return new JSONObject().put("id",TURN).put("status",status).put("items",new JSONArray(items));}
    private static JSONObject thread(JSONObject turn) {return new JSONObject().put("id",THREAD).put("turns",new JSONArray().put(turn));}
    private static void event(String method,JSONObject params) throws Exception {AgentViews.event(new JSONObject().put("method",method).put("params",params.put("threadId",THREAD)));}
    private static void delta(String text) throws Exception {event("item/agentMessage/delta",new JSONObject().put("turnId",TURN).put("itemId","answer").put("delta",text));}
    private static JSONObject currentReply() throws Exception {JSONObject replies=AgentViews.snapshot(THREAD).getJSONArray("turns").getJSONObject(0).getJSONObject("mainReplies");return replies.getJSONObject(replies.keys().next());}
    private static List<JSONObject> drain(SessionEvents.Subscription events) throws Exception {List<JSONObject> result=new ArrayList<>();String line;while((line=events.next(1))!=null){check(!line.contains("@taku.reply"),"Public stream never leaks framed wire");result.add(json(line));}return result;}
    private static void reset() throws Exception {AgentViews.remove(THREAD);Files.deleteIfExists(new File(AgentViews.ROOT,THREAD+".json").toPath());}

    private static void lifecycle() throws Exception {
        AgentViews.save(thread(turn("inProgress",user("user","Forecast"))));
        AgentViews.prepareReply(THREAD,true);
        try(SessionEvents.Subscription events=AgentViews.subscribe(new JSONObject().put("threadId",THREAD))) {
            drain(events);
            event("turn/started",new JSONObject().put("turn",turn("inProgress",user("user","Forecast"))));
            event("item/started",new JSONObject().put("turnId",TURN).put("item",answer("answer","")));
            drain(events);
            for(int i=0;i<"@taku.reply/1\n".length();i++){delta("@taku.reply/1\n".substring(i,i+1));check(drain(events).isEmpty(),"Header fragments are not public text");}
            delta(begin()+line(BLOCK)+line(ROOT)+line(COLLECTION)+line(MONDAY));
            JSONObject early=currentReply();
            check(early.getJSONObject("lifecycle").getString("phase").equals("streaming")&&early.getJSONObject("card")!=null,"Production reducer publishes a useful card while turn is running");
            List<JSONObject> published=drain(events);
            check(published.stream().anyMatch(e->e.getString("method").equals("session/reply")),"Canonical reply uses the existing ordered session event");
            for(JSONObject e:published)if(e.getString("method").equals("session/reply")) {
                JSONObject p=e.getJSONObject("params"),reply=p.getJSONObject("reply");JSONArray items=p.getJSONArray("items");
                check(items.length()==1&&items.getJSONObject(0).getString("replyId").equals(reply.getString("id")),"Reply and sanitized source projection publish atomically");
                check(items.getJSONObject(0).getString("text").equals(reply.getString("readableText")),"GUI and text consumers see exactly the same native projection");
            }
            delta("{\"n\":6");check(drain(events).isEmpty(),"An unfinished JSON record produces no public event");
            delta(",\"type\":\"done\"}\n");
            check(currentReply().getJSONObject("lifecycle").getString("phase").equals("sealed"),"Reducer cannot guess native success from done");
            event("item/completed",new JSONObject().put("turnId",TURN).put("item",answer("final-answer",prefix()+done(6))));
            event("turn/completed",new JSONObject().put("turn",turn("completed",answer("final-answer",prefix()+done(6)))));
            JSONObject completed=currentReply();check(completed.getJSONObject("lifecycle").getString("phase").equals("completed"),"Authoritative native completion seals the same reply");
            check(completed.getString("id").equals(early.getString("id")),"Completion does not replace card identity");drain(events);
            JSONObject read=AgentViews.mainReplyRead(new JSONObject().put("action","read").put("threadId",THREAD).put("turnId",TURN).put("replyId",completed.getString("id")));
            check(read.getBoolean("ok")&&read.getJSONObject("reply").similar(completed),"Open-access read returns the exact GUI snapshot");
            check(AgentViews.readableTurn(THREAD,TURN).equals(completed.getString("readableText")),"Chat result text uses the canonical readable projection");
            JSONObject persisted=json(Files.readString(new File(AgentViews.ROOT,THREAD+".json").toPath()));
            check(persisted.getJSONArray("turns").getJSONObject(0).getJSONObject("mainReplies").getJSONObject(completed.getString("id")).similar(completed),"Terminal checkpoint is durable immediately");
            AgentViews.save(thread(turn("completed",user("history-user","Forecast"),answer("history-answer",prefix()+done(6)))));
            JSONObject renamed=currentReply();check(renamed.getString("id").equals(completed.getString("id"))&&renamed.getJSONObject("provenance").getJSONArray("sourceItemIds").getString(0).equals("history-answer"),"Canonical item renames update aliases without replacing reply identity");
            drain(events);
        }
        reset();
        AgentViews.save(thread(turn("inProgress",user("user","Forecast"),answer("answer",prefix()))));AgentViews.prepareReply(THREAD,true);
        JSONObject before=currentReply();
        AgentViews.save(thread(turn("inProgress",user("history-user","Forecast"),answer("history-answer","@taku.reply/1\n"+begin()))));
        check(currentReply().getString("readableText").equals(before.getString("readableText")),"A canonical read cannot rewind a live accepted prefix");
        event("item/completed",new JSONObject().put("turnId",TURN).put("item",user("steer","Different request")));
        check(currentReply().getJSONObject("lifecycle").getString("code").equals("USER_ANCHOR_CHANGED"),"Steering interrupts the prior anchor honestly");
        delta(line("{\"n\":6,\"type\":\"card\",\"title\":\"late old answer\"}"));
        check(!currentReply().getString("readableText").contains("late old answer"),"Late old-source deltas cannot enter the new user anchor");
        event("item/completed",new JSONObject().put("turnId",TURN).put("item",answer("new-answer","New ordinary answer")));
        check(AgentViews.readableTurn(THREAD,TURN).equals("New ordinary answer"),"A later plain answer is not replaced by an older primary card");
        reset();
        AgentViews.save(thread(turn("inProgress",user("user","Forecast"),answer("answer",prefix()))));AgentViews.prepareReply(THREAD,true);
        String retained=currentReply().getString("readableText");AgentViews.runtimeClosed();
        JSONObject restored=AgentViews.mainReplyRead(new JSONObject().put("action","read").put("threadId",THREAD).put("turnId",TURN));
        check(restored.getJSONArray("replies").getJSONObject(0).getJSONObject("lifecycle").getString("code").equals("RUNTIME_LOST"),"Runtime loss persists an honest interrupted reply");
        AgentViews.save(thread(turn("inProgress",user("history-user","Forecast"),answer("history-answer",prefix()))));AgentViews.prepareReply(THREAD,true);
        check(currentReply().getJSONObject("lifecycle").getString("phase").equals("interrupted")&&currentReply().getString("readableText").equals(retained),"Restart does not turn an unfinished checkpoint back into live success");
        AgentViews.save(thread(turn("completed",user("history-user","Forecast"),answer("history-answer",prefix()+done(6)))));
        check(currentReply().getJSONObject("lifecycle").getString("phase").equals("completed"),"Raw authoritative history can establish completed outcome after restart");
        reset();
        AgentViews.save(thread(turn("inProgress",user("user","Structured"))));AgentViews.prepareReply(THREAD,false);
        event("turn/started",new JSONObject().put("turn",turn("inProgress",user("user","Structured"))));
        event("item/completed",new JSONObject().put("turnId",TURN).put("item",answer("answer","{\"status\":\"completed\"}")));
        check(!AgentViews.snapshot(THREAD).getJSONArray("turns").getJSONObject(0).has("mainReplies"),"Explicit structured mode never creates a primary reply");
        reset();
        AgentViews.save(thread(turn("inProgress",user("user","Forecast"),answer("answer",prefix()))));AgentViews.prepareReply(THREAD,true);
        AgentViews.interruptReply(THREAD,TURN);
        check(currentReply().getJSONObject("lifecycle").getString("code").equals("TURN_INTERRUPTED"),"Actual interrupt control settles the existing presentation");
        reset();
    }

    private static void liveHistory() throws Exception {
        JSONArray turns=new JSONArray();
        for(int i=0;i<24;i++)turns.put(new JSONObject().put("id","history-"+i).put("status","completed").put("items",new JSONArray().put(user("u-"+i,"Earlier request "+i)).put(answer("a-"+i,"Earlier answer "+i))));
        turns.put(turn("inProgress",user("user","Forecast"),answer("planning","Checking the weather"),new JSONObject().put("id","tool").put("type","commandExecution").put("status","completed"),answer("answer","")));
        AgentViews.save(new JSONObject().put("id",THREAD).put("turns",turns));AgentViews.prepareReply(THREAD,true);
        try(SessionEvents.Subscription events=AgentViews.subscribe(new JSONObject().put("threadId",THREAD))) {
            drain(events);
            for(int i=0;i<prefix().length();i++)delta(prefix().substring(i,i+1));
            JSONObject active=AgentViews.snapshot(THREAD).getJSONArray("turns").getJSONObject(24);
            JSONObject reply=active.getJSONObject("mainReplies").getJSONObject(active.getJSONObject("mainReplies").keys().next());
            String id=reply.getString("id");int revision=reply.getInt("revision");drain(events);
            check(reply.getString("readableText").contains("Monday"),"Nullable answer after the last tool publishes through the live fragment path");
            delta("{\"n\":6,\"type\":\"item\",\"blockId\":\"forecast\",\"id\":\"tuesday\",\"label\":\"Tues");
            check(drain(events).isEmpty(),"Incomplete live records stay private with retained history");
            JSONObject read=AgentViews.mainReplyRead(new JSONObject().put("action","read").put("threadId",THREAD).put("turnId",TURN).put("replyId",id));
            check(read.getJSONObject("reply").getInt("revision")==revision,"Native reads retain the accepted revision during unfinished fragments");
            delta("day\"}\n");
            JSONObject after=AgentViews.snapshot(THREAD);JSONObject current=after.getJSONArray("turns").getJSONObject(24).getJSONObject("mainReplies").getJSONObject(id);
            check(current.getString("readableText").contains("Tuesday")&&current.getInt("revision")>revision,"The completed record advances the same active reply");
            for(int i=0;i<24;i++)check(after.getJSONArray("turns").getJSONObject(i).getJSONArray("items").getJSONObject(1).getString("text").equals("Earlier answer "+i),"Live updates retain historical visible answers");
            drain(events);int accepted=current.getInt("revision");
            delta(line("{\"n\":6,\"type\":\"item\",\"blockId\":\"forecast\",\"id\":\"tuesday\",\"label\":\"Tuesday\"}"));
            check(drain(events).isEmpty(),"Exact replay does not republish a live card");
            check(AgentViews.mainReplyRead(new JSONObject().put("action","read").put("threadId",THREAD).put("turnId",TURN).put("replyId",id)).getJSONObject("reply").getInt("revision")==accepted,"Replay preserves the canonical revision");
        }
        reset();
    }

    private static void canonicalCatchup() throws Exception {
        AgentViews.save(thread(turn("inProgress",user("user","Forecast"),answer("answer",prefix()))));AgentViews.prepareReply(THREAD,true);
        String id=currentReply().getString("id"),shorter="@taku.reply/1\n"+begin();
        AgentViews.save(thread(turn("inProgress",user("renamed-user","Forecast"),answer("renamed-answer",shorter))));
        try(SessionEvents.Subscription events=AgentViews.subscribe(new JSONObject().put("threadId",THREAD))) {
            drain(events);int revision=currentReply().getInt("revision");
            String catchup=prefix().substring(shorter.length());
            for(int i=0;i<catchup.length();i++)event("item/agentMessage/delta",new JSONObject().put("turnId",TURN).put("itemId","renamed-answer").put("delta",catchup.substring(i,i+1)));
            check(drain(events).isEmpty()&&currentReply().getInt("revision")==revision,"Canonical prefix catchup consumes overlap without replaying accepted records");
            event("item/started",new JSONObject().put("turnId",TURN).put("item",answer("renamed-answer","")));
            check(currentReply().getString("readableText").contains("Monday"),"Late metadata retains buffered raw source and the accepted card");
            event("item/agentMessage/delta",new JSONObject().put("turnId",TURN).put("itemId","renamed-answer").put("delta",done(6)));
            check(currentReply().getString("id").equals(id)&&currentReply().getJSONObject("lifecycle").getString("phase").equals("sealed"),"New suffix after canonical catchup advances the original reply");
            event("turn/completed",new JSONObject().put("turn",turn("completed",answer("final-answer",prefix()+done(6)))));
            check(currentReply().getJSONObject("lifecycle").getString("phase").equals("completed"),"Final replacement can reconcile buffered fragments and finish honestly");
            drain(events);
        }
        reset();
        AgentViews.save(thread(turn("inProgress",user("user","Forecast"),answer("answer",prefix()))));AgentViews.prepareReply(THREAD,true);
        String next="20000000-0000-0000-0000-000000000002";
        event("turn/started",new JSONObject().put("turn",new JSONObject().put("id",next).put("status","inProgress").put("items",new JSONArray().put(user("next-user","Another request")))));
        check(currentReply().getJSONObject("lifecycle").getString("code").equals("USER_ANCHOR_CHANGED"),"A new turn publishes interruption of the prior active anchor without replaying history");
        reset();
    }

    private static void metadataPreservesScreenshotReply() throws Exception {
        JSONObject invocation = user("user", "Find restaurants").put("content", new JSONArray()
                .put(new JSONObject().put("type", "text").put("text", "Find restaurants"))
                .put(new JSONObject().put("type", "localImage").put("path", "/fixture/captures/invocation.png")));
        AgentViews.save(thread(turn("inProgress", invocation, answer("answer", ""))));
        AgentViews.prepareReply(THREAD, true);
        event("turn/completed", new JSONObject().put("turn", turn("completed", answer("answer", prefix() + done(6)))));
        JSONObject before = currentReply();
        check(before.getJSONObject("lifecycle").getString("phase").equals("completed"),
                "A native completed screenshot request has a shareable canonical reply");

        AgentViews.saveMetadata(new JSONObject().put("id", THREAD).put("name", "Dinner alternatives"));
        JSONObject after = currentReply();
        check(after.getString("id").equals(before.getString("id"))
                        && after.getInt("revision") == before.getInt("revision")
                        && after.getJSONObject("lifecycle").getString("phase").equals("completed"),
                "Refreshing thread metadata does not rewrite the raw screenshot anchor");
        reset();
    }

    private static void reviewedSources() throws Exception {
        AgentViews.save(thread(turn("inProgress",user("user","Forecast"),answer("planning",""))));AgentViews.prepareReply(THREAD,true);
        try(SessionEvents.Subscription events=AgentViews.subscribe(new JSONObject().put("threadId",THREAD))) {
            drain(events);
            event("item/agentMessage/delta",new JSONObject().put("turnId",TURN).put("itemId","planning").put("delta","Checking the weather"));
            event("item/started",new JSONObject().put("turnId",TURN).put("item",new JSONObject().put("id","tool").put("type","commandExecution")));
            event("item/started",new JSONObject().put("turnId",TURN).put("item",answer("answer","")));
            delta(prefix()+done(6));
            JSONObject active=AgentViews.snapshot(THREAD).getJSONArray("turns").getJSONObject(0);
            check(active.optJSONObject("mainReplies")!=null,"A later tool reclassifies nullable planning without disabling the subsequent primary answer");
            check(currentReply().getString("readableText").contains("Monday"),"The actual answer, rather than the earlier planning text, owns the card");
            drain(events);
            event("item/completed",new JSONObject().put("turnId",TURN).put("item",answer("final-answer",prefix()+done(6))));
            event("turn/completed",new JSONObject().put("turn",turn("completed",answer("final-answer",prefix()+done(6)))));
            JSONObject completed=currentReply();String replyId=completed.getString("id");
            JSONArray items=AgentViews.snapshot(THREAD).getJSONArray("turns").getJSONObject(0).getJSONArray("items");
            int carriers=0;
            for(int i=0;i<items.length();i++)if(replyId.equals(items.getJSONObject(i).optString("replyId"))){carriers++;check(items.getJSONObject(i).getString("text").equals(completed.getString("readableText")),"The tagged source item carries exactly the readable answer");}
            check(carriers==1,"Multiple SDK source aliases have exactly one readable-text carrier");
            check(completed.getJSONObject("provenance").getJSONArray("sourceItemIds").length()==2,"Sanitizing duplicate carriers retains both authoritative source identities");
            for(JSONObject published:drain(events))if(published.getString("method").equals("session/reply")) {
                JSONArray projected=published.getJSONObject("params").getJSONArray("items");
                check(projected.length()==1&&replyId.equals(projected.getJSONObject(0).getString("replyId")),"Every alias update satisfies the client's one-carrier stream contract");
            }
            int revision=completed.getInt("revision");String readable=completed.getString("readableText");
            AgentViews.save(thread(turn("completed",user("user","Forecast"),answer("answer",(prefix()+done(6)).replace("Monday 中文","Changed Monday")))));
            JSONObject invalidated=currentReply();
            check(invalidated.getJSONObject("lifecycle").getString("code").equals("SOURCE_CHANGED")&&invalidated.getJSONObject("lifecycle").getString("phase").equals("failed"),"Divergent authoritative history invalidates a completed reply");
            check(invalidated.getInt("revision")>revision&&invalidated.getString("readableText").equals(readable),"Invalidation advances authority while retaining the last accepted content");
            JSONObject persisted=json(Files.readString(new File(AgentViews.ROOT,THREAD+".json").toPath()));
            check(persisted.getJSONArray("turns").getJSONObject(0).getJSONObject("mainReplies").getJSONObject(replyId).getJSONObject("lifecycle").getString("phase").equals("failed"),"Completed-source invalidation is checkpointed for capability consumers");
            AgentViews.save(thread(turn("completed",user("user","Forecast"),answer("answer",prefix()+done(6)))));
            check(currentReply().getJSONObject("lifecycle").getString("phase").equals("failed"),"An older source cannot restore completed authority after invalidation");
            drain(events);
        }
        reset();
    }

    private static JSONObject thought(String id,String... summary) {return new JSONObject().put("id",id).put("type","reasoning").put("summary",new JSONArray(summary)).put("content",new JSONArray());}
    private static void thoughtDelta(String text) throws Exception {event("item/reasoning/summaryTextDelta",new JSONObject().put("turnId",TURN).put("itemId","thought").put("summaryIndex",0).put("delta",text));}
    private static JSONObject viewItem(int index) throws Exception {return AgentViews.snapshot(THREAD).getJSONArray("turns").getJSONObject(0).getJSONArray("items").getJSONObject(index);}

    /** The model's public reasoning summary reaches subscribers as it is written and stays readable afterwards. */
    private static void reasoningRelay() throws Exception {
        AgentViews.save(thread(turn("inProgress",user("user","Plan my week"))));AgentViews.prepareReply(THREAD,true);
        try(SessionEvents.Subscription events=AgentViews.subscribe(new JSONObject().put("threadId",THREAD))) {
            drain(events);
            event("turn/started",new JSONObject().put("turn",turn("inProgress",user("user","Plan my week"))));
            event("item/started",new JSONObject().put("turnId",TURN).put("item",thought("thought")).put("startedAtMs",1_000L));
            List<JSONObject> started=drain(events);JSONObject first=started.get(started.size()-1);
            check(first.getString("method").equals("item/started")&&first.getJSONObject("params").getJSONObject("item").getLong("startedAtMs")==1_000L,"A reasoning item starts with the time the runtime gave it");
            thoughtDelta("**Weighing the week** 中");thoughtDelta("文🙂");
            List<JSONObject> streamed=drain(events);
            check(streamed.size()==2&&streamed.stream().allMatch(e->e.getString("method").equals("item/reasoning/summaryTextDelta")),"Each summary delta is one ordered stream event");
            check(streamed.get(1).getJSONObject("params").getString("delta").equals("文🙂")&&streamed.get(1).getJSONObject("params").getInt("summaryIndex")==0
                &&streamed.get(1).getLong("seq")==streamed.get(0).getLong("seq")+1,"Deltas keep their text, part and relay order");
            check(viewItem(1).getJSONArray("summary").getString(0).equals("**Weighing the week** 中文🙂"),"A reader that attaches late sees the summary so far");
            event("item/reasoning/textDelta",new JSONObject().put("turnId",TURN).put("itemId","thought").put("contentIndex",0).put("delta","raw chain of thought"));
            event("item/reasoning/summaryPartAdded",new JSONObject().put("turnId",TURN).put("itemId","thought").put("summaryIndex",1));
            check(drain(events).isEmpty()&&viewItem(1).getJSONArray("content").length()==0,"Raw reasoning content and part markers are never relayed");
            thoughtDelta("");check(drain(events).isEmpty(),"An empty delta is no event");
            event("item/completed",new JSONObject().put("turnId",TURN).put("item",thought("thought","**Weighing the week** 中文🙂")).put("completedAtMs",22_500L));
            List<JSONObject> completed=drain(events);JSONObject done=completed.get(completed.size()-1).getJSONObject("params").getJSONObject("item");
            check(done.getLong("durationMs")==21_500L&&done.getJSONArray("summary").getString(0).endsWith("中文🙂"),"Completion carries the whole summary and how long it took");
            thoughtDelta("late");check(drain(events).isEmpty(),"A completed summary takes no further text");
            event("item/started",new JSONObject().put("turnId",TURN).put("item",answer("answer","")));delta("Here is your week.");
            event("item/completed",new JSONObject().put("turnId",TURN).put("item",answer("answer","Here is your week.")));
            event("turn/completed",new JSONObject().put("turn",turn("completed",answer("answer","Here is your week."))));
            check(AgentViews.readableTurn(THREAD,TURN).equals("Here is your week."),"The answer text never includes the reasoning");
            drain(events);
            // The end of a chat turn re-projects the thread through the bounded display projection.
            AgentViews.saveMetadata(new JSONObject().put("id",THREAD).put("name","Week plan"));
            check(viewItem(1).getJSONArray("summary").getString(0).endsWith("中文🙂")&&viewItem(1).getLong("durationMs")==21_500L,"The bounded projection keeps the summary and its duration");
            JSONObject persisted=json(Files.readString(new File(AgentViews.ROOT,THREAD+".json").toPath())).getJSONArray("turns").getJSONObject(0).getJSONArray("items").getJSONObject(1);
            check(persisted.getJSONArray("summary").length()==1&&persisted.getLong("durationMs")==21_500L,"The checkpoint keeps them across a relay restart");
            // A full history read has the text but no timing: the duration this relay observed stays.
            AgentViews.save(thread(turn("completed",user("user","Plan my week"),thought("thought","**Weighing the week** 中文🙂"),answer("answer","Here is your week."))));
            check(viewItem(1).getLong("durationMs")==21_500L&&viewItem(1).getJSONArray("summary").length()==1,"History reads keep the observed duration");
            drain(events);
        }
        reset();
        // Subscribing after the summary began: the first delta makes its item, and a late start keeps the text.
        AgentViews.save(thread(turn("inProgress",user("user","Plan my week"))));AgentViews.prepareReply(THREAD,true);
        try(SessionEvents.Subscription events=AgentViews.subscribe(new JSONObject().put("threadId",THREAD))) {
            drain(events);thoughtDelta("Already thinking");
            List<JSONObject> published=drain(events);
            check(published.size()==1&&published.get(0).getString("method").equals("item/reasoning/summaryTextDelta"),"A delta before its item is still relayed once");
            check(viewItem(1).getString("type").equals("reasoning")&&viewItem(1).getJSONArray("summary").getString(0).equals("Already thinking"),"The item is made from its first delta");
            event("item/started",new JSONObject().put("turnId",TURN).put("item",thought("thought")).put("startedAtMs",7L));
            check(viewItem(1).getJSONArray("summary").getString(0).equals("Already thinking")&&viewItem(1).getLong("startedAtMs")==7L,"A late start keeps the text and adds the start time");
            drain(events);
        }
        reset();
        // A long train of thought is bounded by its own budget and never folds the answer beside it.
        String longThought="Weigh the options. ".repeat(474),longAnswer="Plan the day. ".repeat(785);
        JSONArray turns=new JSONArray();
        for(int i=0;i<5;i++)turns.put(new JSONObject().put("id","t-"+i).put("status","completed").put("items",new JSONArray().put(user("u-"+i,"Q"+i)).put(thought("r-"+i,longThought)).put(answer("a-"+i,longAnswer))));
        AgentViews.save(new JSONObject().put("id",THREAD).put("turns",turns));
        AgentViews.saveMetadata(new JSONObject().put("id",THREAD).put("name","Long thoughts"));
        JSONObject bounded=AgentViews.snapshot(THREAD);int kept=0;
        for(int i=0;i<5;i++) {
            JSONArray items=bounded.getJSONArray("turns").getJSONObject(i).getJSONArray("items");
            check(items.getJSONObject(2).getString("text").equals(longAnswer),"Reasoning never spends the answer's display budget");
            JSONObject item=items.getJSONObject(1);check(item.getString("type").equals("reasoning"),"A reasoning item stays in place when its text is not projected");
            if(item.has("summary")) {kept+=item.getJSONArray("summary").getString(0).length();check(item.getJSONArray("summary").getString(0).length()<=8_000,"One summary part is bounded");}
        }
        check(kept>0&&kept<=24_000,"Reasoning summaries share one bounded budget");
        check(bounded.getJSONArray("turns").getJSONObject(4).getJSONArray("items").getJSONObject(1).has("summary")
            &&!bounded.getJSONArray("turns").getJSONObject(0).getJSONArray("items").getJSONObject(1).has("summary"),"The newest reasoning keeps its text first");
        check(bounded.optInt("historyOmittedText")==0,"Bounding reasoning is not reported as omitted conversation text");
        reset();
    }

    private static final String FLIGHT="{\"airline\":\"Air Canada\",\"flightNo\":\"AC 801\",\"status\":\"Flight booked\",\"from\":{\"code\":\"YHZ\",\"time\":\"23:00\",\"date\":\"Nov 2\",\"city\":\"Halifax\"},\"to\":{\"code\":\"KIX\",\"time\":\"09:12\",\"date\":\"Nov 3\",\"city\":\"Osaka\"},\"duration\":\"13h 48m\",\"price\":\"$580\",\"cabin\":\"Premium Economy\"}";
    private static final String DETAIL="[{\"id\":\"detail\",\"label\":\"View detail\",\"reply\":\"Show the details of this flight booking.\",\"style\":\"secondary\"}]";
    private static String presetRecord(int n,String id,String preset,String data,String actions) {
        return line("{\"n\":"+n+",\"type\":\"preset\",\"id\":\""+id+"\",\"preset\":\""+preset+"\",\"text\":\"Here it is.\",\"data\":"+data+(actions==null?"":",\"actions\":"+actions)+"}");
    }
    private static MainReplyStream presetReply(String preset,String data,String actions) {
        MainReplyStream stream=stream();stream.push("@taku.reply/1\n"+begin()+presetRecord(2,"answer",preset,data,actions)+done(3));stream.finish("completed");return stream;
    }

    /** Replies saved while Chat drew presets: every fact stays readable, whatever its shape, and nothing describes a layout. */
    private static void presets() throws Exception {
        MainReplyStream flight=presetReply("flight",FLIGHT,DETAIL);
        check(phase(flight).equals("completed"),"A saved preset reply is begin, one preset record and done");
        JSONObject block=firstBlock(flight);
        check(block.getString("kind").equals("preset")&&block.getJSONObject("config").getString("preset").equals("flight"),"The block keeps the name it was sent with");
        check(block.getJSONObject("data").getJSONObject("to").getString("code").equals("KIX")&&block.getString("text").equals("Here it is."),"The preset block holds the data and the lead-in");
        check(flight.snapshot().getJSONObject("card").keySet().equals(java.util.Set.of("request")),"The card is its data alone");
        check(request(flight).getJSONArray("actions").getJSONObject(0).getString("id").equals("detail"),"Its declared actions stay");
        String readable=flight.snapshot().getString("readableText");
        check(readable.startsWith("Here it is.\n")&&readable.contains("Air Canada")&&readable.contains("Osaka · 09:12 · KIX · Nov 3"),"Copy and history read the preset's facts: "+readable);
        for(String[] odd:new String[][]{{"flight","{\"airline\":\"Air Canada\",\"from\":{\"code\":\"YHZ\",\"time\":\"23:00\"}}","Air Canada"},
                {"boarding_pass","{\"rows\":[{\"name\":\"Seat 12A\",\"gate\":\"B4\"},{\"name\":\"Seat 12B\"}]}","Seat 12A · B4"},
                {"hotel_list","{\"items\":[{\"id\":\"a\",\"title\":\"Lake House\",\"image\":\"http://example.com/a.jpg\"}]}","Lake House"}}) {
            MainReplyStream reply=presetReply(odd[0],odd[1],null);
            check(phase(reply).equals("completed")&&reply.snapshot().getString("readableText").contains(odd[2]),"Data of any shape stays readable: "+odd[0]);
        }

        String[] misuse={
            "@taku.reply/1\n"+begin()+presetRecord(2,"a","flight",FLIGHT,null)+presetRecord(3,"b","flight",FLIGHT,null),
            "@taku.reply/1\n"+begin()+presetRecord(2,"a","flight",FLIGHT,null)+line(BLOCK.replace("\"n\":2","\"n\":3")),
            "@taku.reply/1\n"+begin()+line(BLOCK)+presetRecord(3,"a","flight",FLIGHT,null),
            "@taku.reply/1\n"+begin()+presetRecord(2,"a","flight",FLIGHT,null)+line("{\"n\":3,\"type\":\"action\",\"id\":\"go\",\"label\":\"Go\",\"reply\":\"Go\",\"style\":\"primary\"}"),
            "@taku.reply/1\n"+begin()+presetRecord(2,"a","flight",FLIGHT,"[{\"id\":\"go\",\"label\":\"Go\",\"reply\":\"Go\",\"style\":\"primary\",\"actionRef\":\"forged\"}]"),
            "@taku.reply/1\n"+begin()+presetRecord(2,"a","flight",FLIGHT,null).replace("\"data\"","\"extra\":1,\"data\"")
        };
        for(String wire:misuse) {MainReplyStream stream=stream();stream.push(wire);check(code(stream).equals("INVALID_REPLY_RECORD"),"One preset, alone, with exact fields: "+wire);}
        MainReplyStream crowded=stream();crowded.push("@taku.reply/1\n"+begin()+presetRecord(2,"a","flight",FLIGHT,"[{\"id\":\"a\",\"label\":\"A\",\"reply\":\"A\",\"style\":\"primary\"},{\"id\":\"b\",\"label\":\"B\",\"reply\":\"B\",\"style\":\"secondary\"},{\"id\":\"c\",\"label\":\"C\",\"reply\":\"C\",\"style\":\"secondary\"},{\"id\":\"d\",\"label\":\"D\",\"reply\":\"D\",\"style\":\"secondary\"}]"));
        check(code(crowded).equals("REPLY_LIMIT_EXCEEDED"),"A preset has at most three buttons");
    }

    private static String panelBegin() {return line(json(begin()).put("mode","panel").put("title","Kyoto").toString());}
    private static String module(int n,String id,String preset,String data) {
        return line("{\"n\":"+n+",\"type\":\"preset\",\"id\":\""+id+"\",\"preset\":\""+preset+"\",\"span\":\"half\",\"data\":"+data+"}");
    }
    private static void panelModules() throws Exception {
        MainReplyStream panel=stream();
        panel.push("@taku.reply/1\n"+panelBegin()+module(2,"todo","checklist","{\"title\":\"Before you go\",\"items\":[{\"id\":\"jr\",\"text\":\"Buy the JR pass\",\"done\":true}]}")+module(3,"flight","flight",FLIGHT)+done(4));
        panel.finish("completed");
        String readable=panel.snapshot().getString("readableText");
        check(phase(panel).equals("completed")&&readable.startsWith("Kyoto\n")&&readable.contains("Buy the JR pass")&&readable.contains("Air Canada"),"A saved Panel reads module by module: "+readable);
        // An edit of a Panel from before NSH sends its facts again as plain blocks.
        MainReplyStream edited=stream();
        edited.push("@taku.reply/1\n"+panelBegin()+line(new JSONObject().put("n",2).put("type","block").put("id","todo").put("kind","text").put("text","Buy the JR pass").toString())+done(3));
        edited.finish("completed");
        check(phase(edited).equals("completed")&&edited.snapshot().getJSONObject("card").getJSONObject("request").getString("mode").equals("panel"),"A Panel takes plain data records: "+edited.snapshot());
        MainReplyStream crowded=stream();
        StringBuilder wire=new StringBuilder("@taku.reply/1\n"+panelBegin());
        for(int i=0;i<7;i++)wire.append(module(i+2,"m"+i,"music","{\"title\":\"Kyoto\"}"));
        crowded.push(wire.toString());
        check(phase(crowded).equals("failed"),"A Panel holds at most six modules");
        // The reply keeps why its record was refused, and what came before it (TAKU-583 P1·03).
        MainReplyStream untagged=stream();
        untagged.push("@taku.reply/1\n"+begin()+"{\"n\":2,\"type\":\"block\",\"id\":\"note\",\"kind\":\"text\",\"text\":\"Three new emails.\"}\n"
            +"{\"n\":3,\"type\":\"block\",\"id\":\"count\",\"kind\":\"metric\",\"value\":3}\n");
        JSONObject refused=untagged.snapshot().getJSONObject("lifecycle");
        check(refused.getString("code").equals("INVALID_REPLY_RECORD") && refused.getString("detail").startsWith("record 3 (block): ")
            && refused.getString("detail").contains("value") && refused.getString("detail").length()<=MainReplyStream.DETAIL_CHARS,"The cause stays with the failed reply: "+refused);
        check(untagged.snapshot().getString("readableText").contains("Three new emails."),"What was accepted before stays readable");
    }

    /**
     * Snapshots the last version that drew JSON layouts left on the phone (the app reads the same file,
     * agent-app src/model/savedReplies.test.mjs): a restored thread shows them as they were saved.
     */
    private static void savedSnapshots() throws Exception {
        JSONArray saved=new JSONArray(Files.readString(java.nio.file.Path.of("system/agent-app/src/model/savedReplies.json")));
        for(int i=0;i<saved.length();i++) {
            JSONObject reply=saved.getJSONObject(i);
            JSONObject thread=thread(turn("completed",user("user","Earlier"),answer("answer",reply.getString("readableText")).put("replyId",reply.getString("id"))));
            thread.getJSONArray("turns").getJSONObject(0).put("mainReplies",new JSONObject().put(reply.getString("id"),reply));
            reset();
            Files.writeString(new File(AgentViews.ROOT,THREAD+".json").toPath(),thread.toString());
            JSONObject kept=AgentViews.mainReplyRead(new JSONObject().put("action","read").put("threadId",THREAD).put("turnId",TURN).put("replyId",reply.getString("id"))).getJSONObject("reply");
            check(kept.similar(reply)&&!kept.getString("readableText").isBlank(),"A saved reply is restored as it was: "+i);
            check(MainReplyStream.readable(reply.getJSONObject("card").getJSONObject("request")).contains(reply.getString("readableText").lines().findFirst().orElseThrow()),"Its data still reads as text: "+i);
            check(UiCardRequest.CONTRACT_HASH.equals(reply.getJSONObject("provenance").getString("contractHash")),"It can still be pinned under the current contract: "+i);
            UiCardRequest.validate(reply.getJSONObject("card").getJSONObject("request"));
        }
    }

    private static void memoryCitations() throws Exception {
        String claims = line(new JSONObject().put("n",6).put("type","done")
            .put("memoryIds",new JSONArray().put("not-offered").put("selected")).toString());
        JSONArray offered = new JSONArray().put(new JSONObject().put("id","selected").put("revision",3))
            .put(new JSONObject().put("id","offered-only").put("revision",1));
        reset();
        JSONObject message = user("user","Recommend a restaurant");
        AgentViews.save(thread(turn("inProgress",message)));
        AgentViews.prepareReply(THREAD,true,offered);
        event("turn/started",new JSONObject().put("turn",turn("inProgress",message)));
        JSONObject card = answer("answer",prefix()+claims);
        event("item/completed",new JSONObject().put("turnId",TURN).put("item",card));
        check(!currentReply().getJSONObject("provenance").has("memoryCitations"),"do not expose unfinished citations");
        event("turn/completed",new JSONObject().put("turn",turn("completed",message,card)));
        JSONObject reply=currentReply();
        JSONArray refs=reply.getJSONObject("provenance").getJSONArray("memoryCitations");
        check(refs.length()==1 && refs.getJSONObject(0).getString("id").equals("selected")
            && refs.getJSONObject(0).getInt("revision")==3,"bind only the intersection, with the supplied revision");
        check(!reply.toString().contains("not-offered") && !reply.toString().contains("offered-only"),"discard invented and unused IDs");
        AgentViews.prepareReply(THREAD,true,new JSONArray());
        check(currentReply().getJSONObject("provenance").has("memoryCitations"),"new context keeps original attribution");
        reset();
        AgentViews.save(thread(turn("completed",message,card)));
        AgentViews.prepareReply(THREAD,true,offered);
        check(!currentReply().getJSONObject("provenance").has("memoryCitations"),"historical claims cannot use new evidence");
        reset();
        AgentViews.save(thread(turn("inProgress",message)));
        AgentViews.prepareReply(THREAD,true,new JSONArray());
        event("turn/started",new JSONObject().put("turn",turn("inProgress",message)));
        JSONObject row=new JSONObject().put("id","selected").put("kind","explicit").put("allowUse",true)
                .put("revision",7).put("body","A saved preference").put("citationEligible",true);
        AgentViews.memoryToolDelivered(THREAD,"other",new JSONArray().put(new JSONObject(row.toString()).put("id","not-offered")));
        JSONObject history=new JSONObject().put("id","not-offered").put("revision",1)
                .put("body","A searchable chat message").put("source","org.agentos.agent").put("speaker","user");
        AgentViews.memoryToolDelivered(THREAD,TURN,new JSONArray().put(row).put(history.put("citationEligible",false)));
        event("turn/completed",new JSONObject().put("turn",turn("completed",message,card)));
        JSONObject bound = currentReply();
        JSONArray toolRefs=bound.getJSONObject("provenance").getJSONArray("memoryCitations");
        check(toolRefs.length()==1 && toolRefs.getJSONObject(0).getInt("revision")==7,"tool-only source bound on its own turn");
        check("selected".equals(toolRefs.getJSONObject(0).getString("id")),"searchable chat with profile off is not bound");
        JSONObject q=new JSONObject().put("turnId",TURN).put("replyId",bound.getString("id")).put("replyRevision",bound.getInt("revision"));
        JSONArray groups=AgentViews.citationGroups(THREAD,new JSONArray().put(q).put(new JSONObject(q.toString()).put("replyRevision",0)));
        check(groups.getJSONArray(0).length()==1 && groups.isNull(1),"batch lookup checks reply revision");
        reset();
        AgentViews.save(thread(turn("inProgress",message)));
        AgentViews.prepareReply(THREAD,true,offered);
        event("turn/started",new JSONObject().put("turn",turn("inProgress",message)));
        AgentViews.memoryToolDelivered(THREAD,TURN,new JSONArray().put(row));
        event("turn/completed",new JSONObject().put("turn",turn("completed",message,card)));
        check(!currentReply().getJSONObject("provenance").has("memoryCitations"),"never guess between different revisions of one ID");
        reset();
    }

    public static void main(String[] args) throws Exception {
        recoveredProseAndDiagnostics();completedReplyPreview();
        memoryCitations();incremental();segmentation();missingBegin();readableFallback();rejectedRecords();typedAndSchema();actionsAndBounds();lifecycle();liveHistory();canonicalCatchup();metadataPreservesScreenshotReply();reviewedSources();reasoningRelay();presets();panelModules();savedSnapshots();
        System.out.println("MainReplyHostTest: "+assertions+" assertions passed");
    }
}
