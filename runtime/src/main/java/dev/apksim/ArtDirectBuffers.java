package dev.apksim;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.DoubleBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.nio.MappedByteBuffer;
import java.nio.ReadOnlyBufferException;
import java.nio.ShortBuffer;
import java.util.Arrays;
import java.util.HashMap;

/**
 * Local runtime helpers for translated app calls where Android's {@code ByteBuffer#allocateDirect(int)} differs from
 * OpenJDK: Android allocates a backing {@code byte[]} (pinned or in non-movable space), so {@code hasArray()} is
 * {@code true} on writable buffers and slices/duplicates of them, while read-only views throw
 * {@link ReadOnlyBufferException} from {@code array()}/{@code arrayOffset()} and {@code FileChannel.map} / JNI
 * {@code NewDirectByteBuffer} buffers have {@code hasArray() == false} and throw
 * {@link UnsupportedOperationException}.
 *
 * <p>Uses bulk {@code Unsafe.copyMemory} and SIMD {@link Arrays#mismatch} for dirty-range synchronization, flushes
 * before both reads and writes (including {@code put(ByteBuffer)} sources) to prevent stale mirror clobbering, and
 * skips cleaner/fd reflection on the flush hot path.
 */
public final class ArtDirectBuffers {
  /** Lazy holder so offline tools or non-direct callers never trigger module-opening reflection. */
  private static final class Access {
    static final long BYTE_ARRAY_BASE;
    static final MethodHandle UNSAFE_COPY;
    static final Class<?> DIRECT_BUFFER_CLASS;
    static final MethodHandle DB_ADDRESS;
    static final MethodHandle DB_ATTACHMENT;
    static final MethodHandle DB_CLEANER;
    static final Field MAPPED_FD_FIELD;

    static {
      try {
        Module baseModule = Object.class.getModule();
        Method opens = Module.class.getDeclaredMethod("implAddOpensToAllUnnamed", String.class);
        opens.setAccessible(true);
        opens.invoke(baseModule, "java.nio");
        opens.invoke(baseModule, "sun.nio.ch");
        opens.invoke(baseModule, "jdk.internal.misc");

        Class<?> unsafeClass = Class.forName("jdk.internal.misc.Unsafe");
        Object u = unsafeClass.getMethod("getUnsafe").invoke(null);
        MethodHandles.Lookup lk = MethodHandles.lookup();
        BYTE_ARRAY_BASE = (int) unsafeClass.getMethod("arrayBaseOffset", Class.class).invoke(u, byte[].class);
        UNSAFE_COPY = lk.findVirtual(unsafeClass, "copyMemory",
            MethodType.methodType(void.class, Object.class, long.class, Object.class, long.class, long.class)).bindTo(u);

        Class<?> db = Class.forName("sun.nio.ch.DirectBuffer");
        DIRECT_BUFFER_CLASS = db;
        Method mAddr = db.getMethod("address");
        mAddr.setAccessible(true);
        DB_ADDRESS = lk.unreflect(mAddr).asType(MethodType.methodType(long.class, Object.class));
        Method mAtt = db.getMethod("attachment");
        mAtt.setAccessible(true);
        DB_ATTACHMENT = lk.unreflect(mAtt).asType(MethodType.methodType(Object.class, Object.class));
        Method mCln = db.getMethod("cleaner");
        mCln.setAccessible(true);
        DB_CLEANER = lk.unreflect(mCln).asType(MethodType.methodType(Object.class, Object.class));
      } catch (Throwable t) {
        throw new ExceptionInInitializerError(t);
      }
      Field fdField = null;
      try {
        fdField = MappedByteBuffer.class.getDeclaredField("fd");
        fdField.setAccessible(true);
      } catch (Throwable ignored) {
      }
      MAPPED_FD_FIELD = fdField;
    }
  }

  private static final class Backing {
    final long addr;
    final byte[] arr;
    final byte[] snap;

    Backing(long addr, byte[] arr, byte[] snap) {
      this.addr = addr;
      this.arr = arr;
      this.snap = snap;
    }
  }

  /** Identity-keyed weak reference so mutable ByteBuffer position/limit/contents never break map lookup. */
  private static final class WeakIdentityKey extends WeakReference<Object> {
    final int hash;

    WeakIdentityKey(Object referent, ReferenceQueue<Object> q) {
      super(referent, q);
      this.hash = System.identityHashCode(referent);
    }

    @Override
    public int hashCode() {
      return hash;
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) return true;
      Object mine = get();
      if (mine == null) return false;
      if (o instanceof WeakIdentityKey other) return mine == other.get();
      if (o instanceof LookupProbe probe) return mine == probe.target;
      return false;
    }
  }

  /** Reusable lookup key used under {@code BACKING} monitor to avoid allocating on every buffer access. */
  private static final class LookupProbe {
    int hash;
    Object target;

    LookupProbe set(Object obj) {
      this.target = obj;
      this.hash = System.identityHashCode(obj);
      return this;
    }

    void clear() {
      this.target = null;
    }

    @Override
    public int hashCode() {
      return hash;
    }

    @Override
    public boolean equals(Object o) {
      if (o instanceof WeakIdentityKey k) return target != null && target == k.get();
      return this == o;
    }
  }

  private static final ReferenceQueue<Object> QUEUE = new ReferenceQueue<>();
  private static final HashMap<Object, Backing> BACKING = new HashMap<>();
  private static final LookupProbe PROBE = new LookupProbe();
  private static volatile boolean anyBacked;

  private static void expungeStaleLocked() {
    Reference<?> ref;
    boolean removed = false;
    while ((ref = QUEUE.poll()) != null) {
      BACKING.remove(ref);
      removed = true;
    }
    if (removed && BACKING.isEmpty()) anyBacked = false;
  }

  private static Backing getBackingLocked(Object key) {
    expungeStaleLocked();
    if (BACKING.isEmpty()) return null;
    try {
      return BACKING.get(PROBE.set(key));
    } finally {
      PROBE.clear();
    }
  }

  private static void putBackingLocked(Object key, Backing b) {
    expungeStaleLocked();
    BACKING.put(new WeakIdentityKey(key, QUEUE), b);
  }

  private ArtDirectBuffers() {}

  private static RuntimeException rethrowUnchecked(Throwable t) {
    if (t instanceof RuntimeException re) throw re;
    if (t instanceof Error err) throw err;
    throw new RuntimeException(t);
  }

  private static void copyNativeToByteArray(long addr, byte[] dst, int dstOff, int bytes) {
    try {
      Access.UNSAFE_COPY.invokeExact((Object) null, addr, (Object) dst, Access.BYTE_ARRAY_BASE + dstOff, (long) bytes);
    } catch (Throwable t) {
      throw rethrowUnchecked(t);
    }
  }

  private static void copyByteArrayToNative(byte[] src, int srcOff, long addr, int bytes) {
    try {
      Access.UNSAFE_COPY.invokeExact((Object) src, Access.BYTE_ARRAY_BASE + srcOff, (Object) null, addr, (long) bytes);
    } catch (Throwable t) {
      throw rethrowUnchecked(t);
    }
  }

  private static long directAddress(Object db) {
    try {
      return (long) Access.DB_ADDRESS.invokeExact(db);
    } catch (Throwable t) {
      throw rethrowUnchecked(t);
    }
  }

  private static Object directAttachment(Object db) {
    try {
      return Access.DB_ATTACHMENT.invokeExact(db);
    } catch (Throwable t) {
      throw rethrowUnchecked(t);
    }
  }

  private static Object directCleaner(Object db) {
    try {
      return Access.DB_CLEANER.invokeExact(db);
    } catch (Throwable t) {
      throw rethrowUnchecked(t);
    }
  }

  private static ByteBuffer allocatedDirectRoot(ByteBuffer bb) {
    if (!Access.DIRECT_BUFFER_CLASS.isInstance(bb)) return null;
    Object cur = bb;
    int depth = 0;
    while (Access.DIRECT_BUFFER_CLASS.isInstance(cur) && depth++ < 32) {
      Object att = directAttachment(cur);
      if (att == null) break;
      cur = att;
    }
    if (!Access.DIRECT_BUFFER_CLASS.isInstance(cur) || !(cur instanceof MappedByteBuffer mbb)) return null;
    if (directCleaner(cur) == null) return null; // JNI NewDirectByteBuffer has no cleaner and no backing byte[] on Android.
    if (Access.MAPPED_FD_FIELD != null) {
      try {
        if (Access.MAPPED_FD_FIELD.get(mbb) != null) return null; // FileChannel.map has fd != null and no backing byte[] on Android.
      } catch (Throwable ignored) {
      }
    }
    return mbb;
  }

  private static Backing findBackingLocked(ByteBuffer bb) {
    Backing b = getBackingLocked(bb);
    if (b != null) return b;
    if (!Access.DIRECT_BUFFER_CLASS.isInstance(bb)) return null;
    Object cur = bb;
    int depth = 0;
    while (Access.DIRECT_BUFFER_CLASS.isInstance(cur) && depth++ < 32) {
      Object att = directAttachment(cur);
      if (att == null) break;
      cur = att;
      b = getBackingLocked(cur);
      if (b != null) return b;
    }
    return null;
  }

  private static byte[] syncOnArrayAccess(ByteBuffer root) {
    int cap = root.capacity();
    long addr = directAddress(root);
    synchronized (BACKING) {
      Backing b = getBackingLocked(root);
      if (b == null) {
        byte[] arr = new byte[cap];
        if (cap > 0) copyNativeToByteArray(addr, arr, 0, cap);
        b = new Backing(addr, arr, arr.clone());
        putBackingLocked(root, b);
        anyBacked = true;
        return arr;
      }
      if (cap > 0) {
        if (Arrays.mismatch(b.arr, b.snap) < 0) {
          copyNativeToByteArray(b.addr, b.arr, 0, cap);
          System.arraycopy(b.arr, 0, b.snap, 0, cap);
        } else {
          byte[] live = new byte[cap];
          copyNativeToByteArray(b.addr, live, 0, cap);
          int dirtyFirst = -1;
          int dirtyLast = -1;
          for (int i = 0; i < cap; i++) {
            byte mem = live[i];
            if (mem != b.snap[i]) {
              b.arr[i] = mem;
              b.snap[i] = mem;
            } else if (b.arr[i] != b.snap[i]) {
              live[i] = b.arr[i];
              b.snap[i] = b.arr[i];
              if (dirtyFirst < 0) dirtyFirst = i;
              dirtyLast = i;
            }
          }
          if (dirtyFirst >= 0) {
            copyByteArrayToNative(live, dirtyFirst, b.addr + dirtyFirst, dirtyLast - dirtyFirst + 1);
          }
        }
      }
      return b.arr;
    }
  }

  private static void flushJavaArrayMutations(ByteBuffer bb) {
    if (!anyBacked || bb == null || !bb.isDirect()) return;
    synchronized (BACKING) {
      Backing b = findBackingLocked(bb);
      if (b == null || b.arr.length == 0) return;
      int first = Arrays.mismatch(b.arr, b.snap);
      if (first < 0) return;
      int last = b.arr.length - 1;
      while (last > first && b.arr[last] == b.snap[last]) last--;
      int len = last - first + 1;
      copyByteArrayToNative(b.arr, first, b.addr + first, len);
      System.arraycopy(b.arr, first, b.snap, first, len);
    }
  }

  public static boolean hasArray(Buffer buf) {
    if (!buf.isDirect() || !(buf instanceof ByteBuffer bb)) return buf.hasArray();
    if (bb.isReadOnly()) return false;
    return allocatedDirectRoot(bb) != null;
  }

  public static int arrayOffset(Buffer buf) {
    if (!buf.isDirect() || !(buf instanceof ByteBuffer bb)) return buf.arrayOffset();
    ByteBuffer root = allocatedDirectRoot(bb);
    if (root == null) throw new UnsupportedOperationException();
    if (bb.isReadOnly()) throw new ReadOnlyBufferException();
    return (int) (directAddress(bb) - directAddress(root));
  }

  public static byte[] array(ByteBuffer bb) {
    if (!bb.isDirect()) return bb.array();
    ByteBuffer root = allocatedDirectRoot(bb);
    if (root == null) throw new UnsupportedOperationException();
    if (bb.isReadOnly()) throw new ReadOnlyBufferException();
    return syncOnArrayAccess(root);
  }

  public static Object bufferArray(Buffer buf) {
    if (buf instanceof ByteBuffer bb) return array(bb);
    return buf.array();
  }

  public static byte get(ByteBuffer bb) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.get();
  }

  public static byte get(ByteBuffer bb, int index) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.get(index);
  }

  public static ByteBuffer get(ByteBuffer bb, byte[] dst) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.get(dst);
  }

  public static ByteBuffer get(ByteBuffer bb, byte[] dst, int offset, int length) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.get(dst, offset, length);
  }

  public static ByteBuffer get(ByteBuffer bb, int index, byte[] dst) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.get(index, dst);
  }

  public static ByteBuffer get(ByteBuffer bb, int index, byte[] dst, int offset, int length) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.get(index, dst, offset, length);
  }

  public static short getShort(ByteBuffer bb) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.getShort();
  }

  public static short getShort(ByteBuffer bb, int index) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.getShort(index);
  }

  public static char getChar(ByteBuffer bb) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.getChar();
  }

  public static char getChar(ByteBuffer bb, int index) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.getChar(index);
  }

  public static int getInt(ByteBuffer bb) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.getInt();
  }

  public static int getInt(ByteBuffer bb, int index) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.getInt(index);
  }

  public static long getLong(ByteBuffer bb) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.getLong();
  }

  public static long getLong(ByteBuffer bb, int index) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.getLong(index);
  }

  public static float getFloat(ByteBuffer bb) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.getFloat();
  }

  public static float getFloat(ByteBuffer bb, int index) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.getFloat(index);
  }

  public static double getDouble(ByteBuffer bb) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.getDouble();
  }

  public static double getDouble(ByteBuffer bb, int index) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.getDouble(index);
  }

  public static ByteBuffer put(ByteBuffer bb, byte b) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.put(b);
  }

  public static ByteBuffer put(ByteBuffer bb, int index, byte b) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.put(index, b);
  }

  public static ByteBuffer put(ByteBuffer bb, byte[] src) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.put(src);
  }

  public static ByteBuffer put(ByteBuffer bb, byte[] src, int offset, int length) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.put(src, offset, length);
  }

  public static ByteBuffer put(ByteBuffer bb, int index, byte[] src) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.put(index, src);
  }

  public static ByteBuffer put(ByteBuffer bb, int index, byte[] src, int offset, int length) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.put(index, src, offset, length);
  }

  public static ByteBuffer put(ByteBuffer bb, ByteBuffer src) {
    if (anyBacked) {
      flushJavaArrayMutations(bb);
      flushJavaArrayMutations(src);
    }
    return bb.put(src);
  }

  public static ByteBuffer put(ByteBuffer bb, int index, ByteBuffer src, int offset, int length) {
    if (anyBacked) {
      flushJavaArrayMutations(bb);
      flushJavaArrayMutations(src);
    }
    return bb.put(index, src, offset, length);
  }

  public static ByteBuffer putShort(ByteBuffer bb, short value) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.putShort(value);
  }

  public static ByteBuffer putShort(ByteBuffer bb, int index, short value) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.putShort(index, value);
  }

  public static ByteBuffer putChar(ByteBuffer bb, char value) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.putChar(value);
  }

  public static ByteBuffer putChar(ByteBuffer bb, int index, char value) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.putChar(index, value);
  }

  public static ByteBuffer putInt(ByteBuffer bb, int value) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.putInt(value);
  }

  public static ByteBuffer putInt(ByteBuffer bb, int index, int value) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.putInt(index, value);
  }

  public static ByteBuffer putLong(ByteBuffer bb, long value) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.putLong(value);
  }

  public static ByteBuffer putLong(ByteBuffer bb, int index, long value) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.putLong(index, value);
  }

  public static ByteBuffer putFloat(ByteBuffer bb, float value) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.putFloat(value);
  }

  public static ByteBuffer putFloat(ByteBuffer bb, int index, float value) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.putFloat(index, value);
  }

  public static ByteBuffer putDouble(ByteBuffer bb, double value) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.putDouble(value);
  }

  public static ByteBuffer putDouble(ByteBuffer bb, int index, double value) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.putDouble(index, value);
  }

  public static ByteBuffer compact(ByteBuffer bb) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.compact();
  }

  public static ByteBuffer slice(ByteBuffer bb) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.slice();
  }

  public static ByteBuffer slice(ByteBuffer bb, int index, int length) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.slice(index, length);
  }

  public static ByteBuffer duplicate(ByteBuffer bb) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.duplicate();
  }

  public static ByteBuffer asReadOnlyBuffer(ByteBuffer bb) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.asReadOnlyBuffer();
  }

  public static CharBuffer asCharBuffer(ByteBuffer bb) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.asCharBuffer();
  }

  public static ShortBuffer asShortBuffer(ByteBuffer bb) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.asShortBuffer();
  }

  public static IntBuffer asIntBuffer(ByteBuffer bb) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.asIntBuffer();
  }

  public static LongBuffer asLongBuffer(ByteBuffer bb) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.asLongBuffer();
  }

  public static FloatBuffer asFloatBuffer(ByteBuffer bb) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.asFloatBuffer();
  }

  public static DoubleBuffer asDoubleBuffer(ByteBuffer bb) {
    if (anyBacked) flushJavaArrayMutations(bb);
    return bb.asDoubleBuffer();
  }
}
