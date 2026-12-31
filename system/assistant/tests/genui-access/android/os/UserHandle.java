package android.os;

public final class UserHandle {
    private final int user;

    private UserHandle(int user) { this.user = user; }

    public static UserHandle getUserHandleForUid(int uid) { return new UserHandle(uid / 100_000); }
    @Override public boolean equals(Object other) { return other instanceof UserHandle handle && handle.user == user; }
    @Override public int hashCode() { return user; }
}
