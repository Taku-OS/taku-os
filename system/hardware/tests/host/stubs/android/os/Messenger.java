package android.os;
public class Messenger { public final java.util.List<String> reasons = new java.util.concurrent.CopyOnWriteArrayList<>(); public void send(Message m) { reasons.add(m.getData().getString("reason")); } }
