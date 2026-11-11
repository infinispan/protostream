package org.infinispan.protostream;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

import org.infinispan.protostream.descriptors.Descriptor;
import org.infinispan.protostream.descriptors.EnumValueDescriptor;
import org.infinispan.protostream.descriptors.FieldDescriptor;
import org.infinispan.protostream.descriptors.Type;
import org.infinispan.protostream.descriptors.WireType;

/**
 * A lazy, field-addressable editor over the encoded bytes of a protobuf message.
 * <p>
 * Construction performs a single linear scan that records the byte span of each top-level field
 * occurrence, without decoding any values and without recursing into nested messages. Fields can then
 * be read and modified selectively:
 * <ul>
 * <li><strong>Reads</strong> decode only the requested field (or the leaf of a dotted path).</li>
 * <li><strong>Writes</strong> mark the field dirty and encode the new value lazily.</li>
 * <li><strong>Emission</strong> produces a spliced byte stream in which untouched field spans are
 * copied verbatim (bit-for-bit), unknown fields are always preserved, and the original field order
 * is maintained. Only the modified fields are re-encoded.</li>
 * </ul>
 * Nested messages are addressed through {@link #nestedEditor(FieldDescriptor, int)}, which is a new
 * editor over the raw nested span — created (and indexed) only when a path actually descends into it.
 * <p>
 * An editor is single-threaded and intended to be used on one entry at a time (e.g. inside a cache
 * {@code compute}). It holds a reference to the input array and never mutates it; it is not
 * marshallable.
 * <p>
 * Reads always reflect the original bytes: reading a field after editing it returns the value
 * before the edit. The pending edits are materialized only by emission
 * ({@link #toByteArray()} / {@link #writeTo(RandomAccessOutputStream)}).
 * <p>
 * Map fields are not supported: read and write operations that target a map field, or a property
 * path that traverses one, are rejected with {@link IllegalArgumentException}. Span-level access
 * ({@link #hasField(FieldDescriptor)} and {@link #getCount(FieldDescriptor)}) still works, and
 * unmodified map occurrences are passed through verbatim on emission.
 * <p>
 * Occurrences whose wire type is incompatible with the field's declared type are treated as
 * unknown data, exactly as protobuf readers treat them: they are invisible to reads and edits,
 * and are always passed through verbatim on emission.
 *
 * @since 6.0.14
 */
public final class ProtobufMessageEditor {

   /**
    * Maximum number of segments in a property path applied via {@link #apply}. Paths are caller
    * supplied and traversed recursively, so a bound is required to prevent {@code StackOverflowError}
    * on hostile input; real schemas nest far less deeply than this.
    */
   private static final int MAX_PATH_DEPTH = 256;

   /**
    * Maximum message nesting examined by the field-wise structural comparison of encoded values
    * (see {@link #matchesMessage}). Messages nested deeper than this are never equal, a
    * conservative answer like every other undecodable case.
    */
   private static final int MAX_STRUCTURE_COMPARE_DEPTH = 100;

   /**
    * The largest valid protobuf field number, 2^29 - 1.
    */
   private static final int MAX_FIELD_NUMBER = (1 << 29) - 1;

   private final ImmutableSerializationContext serCtx;
   private final Descriptor descriptor;
   private final byte[] bytes;

   // Field span index: one entry per top-level field occurrence, in wire order.
   private int[] fieldNumbers;
   private int[] wireTypes;
   private int[] starts;
   private int[] ends;
   private int fieldCount;

   // Per-field edit state, keyed by field number (insertion order).
   private final Map<Integer, FieldEdit> edits = new LinkedHashMap<>();

   // Cached nested editors created by {@link #apply}, keyed by field number, so that successive
   // operations on the same nested path accumulate on the same nested state. The parallel map
   // records the original-occurrence index each cached editor writes back to.
   private final Map<Integer, ProtobufMessageEditor> nestedEditors = new LinkedHashMap<>();
   private final Map<Integer, Integer> nestedWritebackOccurrences = new LinkedHashMap<>();

   private ProtobufMessageEditor(ImmutableSerializationContext serCtx, Descriptor descriptor, byte[] bytes) throws IOException {
      this.serCtx = serCtx;
      this.descriptor = descriptor;
      this.bytes = bytes;
      int capacity = Math.max(8, bytes.length / 16);
      this.fieldNumbers = new int[capacity];
      this.wireTypes = new int[capacity];
      this.starts = new int[capacity];
      this.ends = new int[capacity];
      indexTopLevelFields(bytes);
   }

   /**
    * Creates an editor over the encoded bytes of a message.
    * <p>
    * Created without a serialization context: values can be read and scalar/bytes fields written, but
    * message-typed values cannot be marshalled/unmarshalled (see {@link #readPath(String[])},
    * {@link #setField(FieldDescriptor, Object)}).
    *
    * @param descriptor   the message descriptor
    * @param messageBytes the raw (unwrapped) protobuf bytes of the message
    * @throws IOException if the message bytes are malformed
    */
   public static ProtobufMessageEditor of(Descriptor descriptor, byte[] messageBytes) throws IOException {
      return of(null, descriptor, messageBytes);
   }

   /**
    * Creates an editor over the encoded bytes of a message.
    *
    * @param serCtx       the serialization context, used to marshall/unmarshall message-typed values
    * @param descriptor   the message descriptor
    * @param messageBytes the raw (unwrapped) protobuf bytes of the message
    * @throws IOException if the message bytes are malformed
    */
   public static ProtobufMessageEditor of(ImmutableSerializationContext serCtx, Descriptor descriptor, byte[] messageBytes) throws IOException {
      Objects.requireNonNull(descriptor, "descriptor cannot be null");
      Objects.requireNonNull(messageBytes, "messageBytes cannot be null");
      return new ProtobufMessageEditor(serCtx, descriptor, messageBytes);
   }

   public Descriptor getDescriptor() {
      return descriptor;
   }

   /**
    * @return true if at least one wire-compatible occurrence of the given field is present
    */
   public boolean hasField(FieldDescriptor fd) {
      requireField(fd);
      return findFirstCompatibleOccurrence(fd) >= 0;
   }

   /**
    * @return the number of wire-compatible occurrences of the given field (occurrences whose wire
    * type is incompatible with the declared type count as unknown data)
    */
   public int getCount(FieldDescriptor fd) {
      requireField(fd);
      int count = 0;
      for (int i = 0; i < fieldCount; i++) {
         if (fieldNumbers[i] == fd.getNumber() && isWireCompatible(fd, wireTypes[i])) count++;
      }
      return count;
   }

   /**
    * Decodes the first occurrence of the given field.
    *
    * @return the decoded value ({@code Integer}/{@code Long}/{@code Float}/{@code Double}/{@code
    * Boolean}/{@code String}/{@code byte[]} depending on the field type), or {@code null} if the field
    * is absent
    */
   public Object readField(FieldDescriptor fd) throws IOException {
      requireField(fd);
      requireNotMap(fd);
      int i = findFirstCompatibleOccurrence(fd);
      if (i < 0) return null;
      List<Object> values = decodeValues(fd, bytes, starts[i], ends[i]);
      // a zero-length packed occurrence carries no values
      return values.isEmpty() ? null : values.get(0);
   }

   /**
    * Decodes all occurrences of the given field, in wire order.
    *
    * @return an (possibly empty) list of decoded values
    */
   public List<Object> readRepeated(FieldDescriptor fd) throws IOException {
      requireField(fd);
      requireNotMap(fd);
      return decodeFieldValues(this, fd);
   }

   /**
    * Returns the raw (undecoded) bytes of a nested message field occurrence.
    *
    * @param fd         a message-typed field descriptor
    * @param occurrence the zero-based occurrence index
    * @return the nested message bytes, or {@code null} if the occurrence is absent
    */
   public byte[] getMessageBytes(FieldDescriptor fd, int occurrence) throws IOException {
      requireField(fd);
      requireNotMap(fd);
      requireMessageType(fd);
      int i = compatibleSpanIndex(fd, occurrence);
      if (i < 0) return null;
      return readDelimitedBytes(bytes, starts[i], ends[i]);
   }

   /**
    * Creates a new editor over the raw bytes of a nested message field occurrence, lazily. The nested
    * span is indexed only when this method is called; siblings of the nested message are never
    * indexed by this call.
    *
    * @param fd         a message-typed field descriptor
    * @param occurrence the zero-based occurrence index
    * @return an editor over the nested message (over an empty message if the occurrence is absent)
    */
   public ProtobufMessageEditor nestedEditor(FieldDescriptor fd, int occurrence) throws IOException {
      requireField(fd);
      requireNotMap(fd);
      requireMessageType(fd);
      byte[] nested = getMessageBytes(fd, occurrence);
      if (nested == null) nested = new byte[0];
      return new ProtobufMessageEditor(serCtx, fd.getMessageType(), nested);
   }

   /**
    * Reads a dotted property path, decoding only the fields along the path. Intermediate messages are
    * traversed through lazily-created nested editors; the leaf is decoded on demand.
    * <p>
    * For a message-typed leaf the value is materialized into a Java object using the serialization
    * context (requiring {@link #of(ImmutableSerializationContext, Descriptor, byte[])}).
    * <p>
    * Mirrors the conventional read semantics: an absent field yields {@code null}; a repeated leaf
    * yields a list of values.
    *
    * @param path the property path (field names, no indices)
    * @return the decoded leaf value
    */
   public Object readPath(String[] path) throws IOException {
      Objects.requireNonNull(path, "path cannot be null");
      if (path.length == 0) throw new IllegalArgumentException("path must not be empty");
      Descriptor currentDescriptor = descriptor;
      ProtobufMessageEditor current = this;
      for (int i = 0; i < path.length; i++) {
         FieldDescriptor fd = currentDescriptor.findFieldByName(path[i]);
         if (fd == null) {
            throw new IllegalArgumentException("Unknown field '" + path[i] + "' in message " + currentDescriptor.getFullName());
         }
         requireNotMap(fd);
         if (i < path.length - 1) {
            if (!isMessage(fd)) {
               throw new IllegalArgumentException("Field '" + path[i] + "' is not a message type, cannot traverse into it");
            }
            byte[] nested = current.getMessageBytes(fd, 0);
            if (nested == null) return null;
            current = new ProtobufMessageEditor(serCtx, fd.getMessageType(), nested);
            currentDescriptor = fd.getMessageType();
         } else {
            if (isMessage(fd)) {
               // single pass over the span index: linear in the number of occurrences
               List<Object> values = new ArrayList<>();
               for (int j = 0; j < current.fieldCount; j++) {
                  if (current.fieldNumbers[j] == fd.getNumber() && isWireCompatible(fd, current.wireTypes[j])) {
                     values.add(materialize(fd.getMessageType().getFullName(),
                           readDelimitedBytes(current.bytes, current.starts[j], current.ends[j])));
                  }
               }
               if (values.isEmpty()) return null;
               return fd.isRepeated() ? values : values.get(0);
            }
            List<Object> values = new ArrayList<>();
            for (int j = 0; j < current.fieldCount; j++) {
               if (current.fieldNumbers[j] == fd.getNumber() && isWireCompatible(fd, current.wireTypes[j])) {
                  values.addAll(decodeValues(fd, current.bytes, current.starts[j], current.ends[j]));
               }
            }
            if (values.isEmpty()) return null;
            return fd.isRepeated() ? values : values.get(0);
         }
      }
      return null;
   }

   /**
    * Replaces all occurrences of the given field with a single value. A {@code null} value removes the
    * field.
    *
    * @throws IOException if a message-typed value cannot be marshalled
    */
   public void setField(FieldDescriptor fd, Object value) throws IOException {
      setValues(fd, value == null ? Collections.emptyList() : List.of(value));
   }

   /**
    * Replaces all occurrences of the given field with the given values (in order). An empty collection
    * removes the field. All values are converted before any state is touched, so a value that cannot
    * be converted leaves the editor unchanged, like {@link #addField(FieldDescriptor, Object)}.
    *
    * @throws IOException if a message-typed value cannot be marshalled
    */
   public void setValues(FieldDescriptor fd, Collection<? extends Object> values) throws IOException {
      Objects.requireNonNull(values, "values cannot be null");
      requireField(fd);
      requireNotMap(fd);
      List<Object> converted = new ArrayList<>();
      for (Object v : values) {
         if (v != null) {
            converted.add(convert(fd, v));
         }
      }
      FieldEdit edit = editFor(fd);
      invalidateNested(fd);
      if (converted.isEmpty()) {
         // SET to empty removes the field. When the field is already absent and there is no pending
         // state of any kind, this is a true no-op: no edit entry, hasChanges() stays false and the
         // output stays bit-identical (mirrors the no-op REMOVE semantics).
         if (!edit.deleted && !edit.replaced && edit.add.isEmpty() && edit.created.isEmpty()
               && edit.occurrenceOverrides.isEmpty() && edit.removedOccurrences.isEmpty()
               && getCount(fd) == 0) {
            edits.remove(fd.getNumber());
            return;
         }
         edit.replaced = true;
         edit.deleted = true;
         edit.removedOccurrences.clear();
         edit.remove.clear();
         edit.add.clear();
         edit.occurrenceOverrides.clear();
         edit.created.clear();
         edit.pathCreatedReplacements.clear();
         return;
      }
      edit.replaced = true;
      edit.deleted = false;
      edit.removedOccurrences.clear();
      edit.remove.clear();
      edit.add.clear();
      edit.occurrenceOverrides.clear();
      edit.created.clear();
      edit.pathCreatedReplacements.clear();
      edit.add.addAll(converted);
   }

   /**
    * Appends one value as a new occurrence of the given field (typically used on repeated fields;
    * on a singular field it appends a duplicate occurrence, which protobuf readers resolve
    * last-wins). A {@code null} value is ignored: unlike SET, where {@code null} removes the
    * field, adding null is meaningless.
    *
    * @throws IOException if a message-typed value cannot be marshalled. The call converts the
    *                     value before touching any state, so a failed call leaves the editor
    *                     exactly as it was.
    */
   public void addField(FieldDescriptor fd, Object value) throws IOException {
      requireField(fd);
      Object converted = convert(fd, value);
      if (converted == null) return;
      FieldEdit edit = editFor(fd);
      invalidateNested(fd);
      edit.add.add(converted);
   }

   /**
    * Removes all occurrences of the given field. Removing a field that is absent and has no other
    * pending state is a true no-op: {@link #hasChanges()} stays false and the output is unchanged.
    */
   public void removeField(FieldDescriptor fd) {
      requireField(fd);
      FieldEdit edit = editFor(fd);
      invalidateNested(fd);
      edit.replaced = false;
      edit.deleted = true;
      edit.removedOccurrences.clear();
      edit.remove.clear();
      edit.add.clear();
      edit.occurrenceOverrides.clear();
      edit.created.clear();
      edit.pathCreatedReplacements.clear();
      // a field with no original occurrences suppresses nothing: the deletion (and any pending
      // state just cleared) cannot affect the output, so drop the edit entry entirely
      if (getCount(fd) == 0) {
         edits.remove(fd.getNumber());
      }
   }

   /**
    * The effective bytes of a message-field occurrence, honoring a pending per-occurrence
    * override recorded by an earlier dotted-path edit.
    */
   private byte[] effectiveMessageBytes(FieldDescriptor fd, FieldEdit edit, int occurrence, int span) throws IOException {
      if (edit != null && edit.occurrenceOverrides.get(occurrence) instanceof byte[] b) {
         return b;
      }
      return readDelimitedBytes(bytes, starts[span], ends[span]);
   }

   /**
    * Does any wire-compatible occurrence of a non-message field (or pending addition) match the
    * converted value? Used to keep a non-matching REMOVE a true no-op.
    */
   private boolean matchesAnyScalarOccurrence(FieldDescriptor fd, FieldEdit edit, Object converted) throws IOException {
      if (edit != null && indexOfMatch(edit.add, converted) >= 0) {
         return true;
      }
      return matchesOriginalScalarOccurrence(fd, converted);
   }

   /**
    * Does any wire-compatible original occurrence of a non-message field decode to the converted value?
    */
   private boolean matchesOriginalScalarOccurrence(FieldDescriptor fd, Object converted) throws IOException {
      for (int i = 0; i < fieldCount; i++) {
         if (fieldNumbers[i] == fd.getNumber() && isWireCompatible(fd, wireTypes[i])) {
            for (Object v : decodeValues(fd, bytes, starts[i], ends[i])) {
               if (matches(v, converted)) {
                  return true;
               }
            }
         }
      }
      return false;
   }

   /**
    * The wire-compatible occurrence indexes of message-field occurrences whose effective value
    * (including a pending per-occurrence override) matches the converted value.
    */
   private List<Integer> matchingMessageOccurrences(FieldDescriptor fd, FieldEdit edit, byte[] converted,
                                                    boolean structural) throws IOException {
      List<Integer> matched = new ArrayList<>();
      int occurrence = 0;
      for (int i = 0; i < fieldCount; i++) {
         if (fieldNumbers[i] == fd.getNumber() && isWireCompatible(fd, wireTypes[i])) {
            if (edit == null || !edit.removedOccurrences.contains(occurrence)) {
               byte[] effective = effectiveMessageBytes(fd, edit, occurrence, i);
               if (matchesMessage(fd, effective, converted, structural)) {
                  matched.add(occurrence);
               }
            }
            occurrence++;
         }
      }
      return matched;
   }

   /**
    * Compares two encoded message values. Byte-identical values always match; when {@code structural}
    * is set (the caller supplied a Java value rather than raw encoded bytes) and a serialization
    * context with a marshaller for the field type is available, the values are also materialized and
    * compared structurally, so semantically equal occurrences encoded differently (field order,
    * packed/unpacked, unknown fields) still match. A marshallable bean is not required to override
    * {@code equals}, so a failed Java comparison also falls back to the decoded structure rather than
    * depending on identity equality. When materialization fails — typically because
    * one of the values is a partial message created by a dotted-path edit, which a marshaller with
    * required or primitive-valued fields cannot read — the comparison falls back to a
    * marshaller-free, field-wise decoding of both values (see {@link #fieldWiseEquals}).
    */
   private boolean matchesMessage(FieldDescriptor fd, byte[] a, byte[] b, boolean structural) {
      if (Arrays.equals(a, b)) {
         return true;
      }
      if (!structural || serCtx == null) {
         return false;
      }
      String typeName = fd.getMessageType().getFullName();
      Object left;
      Object right;
      try {
         left = materialize(typeName, a);
         right = materialize(typeName, b);
      } catch (IOException | RuntimeException e) {
         // at least one value cannot be materialized: compare the decoded fields instead, so a
         // value can still be removed from an occurrence this editor created itself
         return fieldWiseEquals(fd.getMessageType(), a, b, 0);
      }
      if (Objects.equals(left, right)) {
         return true;
      }
      // a marshallable bean is not required to override equals/hashCode, so two semantically equal
      // messages can materialize to distinct objects that are never equal; fall back to a structural
      // comparison so a REMOVE by Java value does not depend on identity equality
      return fieldWiseEquals(fd.getMessageType(), a, b, 0);
   }

   /**
    * A marshaller-free structural comparison of two encoded messages: the decoded values of every
    * declared field are compared, so a different field order, a packed/unpacked encoding or
    * unknown fields do not prevent a match. A singular field absent from one side matches the
    * type default on the other, exactly as protobuf readers observe it; repeated fields compare
    * their values in order. Nested message values are compared recursively. Map fields, which
    * cannot be decoded here, compare their undecoded entry payloads as an unordered multiset.
    * The comparison is conservative: values that cannot be decoded are never equal.
    */
   private static boolean fieldWiseEquals(Descriptor descriptor, byte[] a, byte[] b, int depth) {
      if (depth > MAX_STRUCTURE_COMPARE_DEPTH) {
         return false;
      }
      ProtobufMessageEditor left;
      ProtobufMessageEditor right;
      try {
         left = new ProtobufMessageEditor(null, descriptor, a);
         right = new ProtobufMessageEditor(null, descriptor, b);
      } catch (IOException | RuntimeException e) {
         return false;
      }
      try {
         for (FieldDescriptor fd : descriptor.getFields()) {
            if (fd.isMap() || fd.getType() == Type.MAP) {
               if (!rawValuesEqual(sortedRawFieldValues(left, fd), sortedRawFieldValues(right, fd))) {
                  return false;
               }
            } else if (isMessage(fd)) {
               List<Object> lv = decodeFieldValues(left, fd);
               List<Object> rv = decodeFieldValues(right, fd);
               if (lv.size() != rv.size()) {
                  return false;
               }
               for (int i = 0; i < lv.size(); i++) {
                  byte[] x = (byte[]) lv.get(i);
                  byte[] y = (byte[]) rv.get(i);
                  if (!Arrays.equals(x, y) && !fieldWiseEquals(fd.getMessageType(), x, y, depth + 1)) {
                     return false;
                  }
               }
            } else if (fd.isRepeated()) {
               if (!valuesEqual(decodeFieldValues(left, fd), decodeFieldValues(right, fd))) {
                  return false;
               }
            } else {
               if (!singularValuesEqual(fd, decodeFieldValues(left, fd), decodeFieldValues(right, fd))) {
                  return false;
               }
            }
         }
      } catch (IOException | RuntimeException e) {
         return false;
      }
      return true;
   }

   /**
    * The decoded values of all wire-compatible occurrences of the field, in wire order.
    */
   private static List<Object> decodeFieldValues(ProtobufMessageEditor editor, FieldDescriptor fd) throws IOException {
      List<Object> values = new ArrayList<>();
      for (int i = 0; i < editor.fieldCount; i++) {
         if (editor.fieldNumbers[i] == fd.getNumber() && isWireCompatible(fd, editor.wireTypes[i])) {
            values.addAll(decodeValues(fd, editor.bytes, editor.starts[i], editor.ends[i]));
         }
      }
      return values;
   }

   /**
    * The undecoded, length-delimited payloads of all wire-compatible occurrences of the field,
    * sorted, so map entries compare as an unordered multiset.
    */
   private static List<byte[]> sortedRawFieldValues(ProtobufMessageEditor editor, FieldDescriptor fd) throws IOException {
      List<byte[]> values = new ArrayList<>();
      for (int i = 0; i < editor.fieldCount; i++) {
         if (editor.fieldNumbers[i] == fd.getNumber() && isWireCompatible(fd, editor.wireTypes[i])) {
            values.add(readDelimitedBytes(editor.bytes, editor.starts[i], editor.ends[i]));
         }
      }
      values.sort(Arrays::compare);
      return values;
   }

   private static boolean rawValuesEqual(List<byte[]> l, List<byte[]> r) {
      if (l.size() != r.size()) {
         return false;
      }
      for (int i = 0; i < l.size(); i++) {
         if (!Arrays.equals(l.get(i), r.get(i))) {
            return false;
         }
      }
      return true;
   }

   private static boolean valuesEqual(List<Object> l, List<Object> r) {
      if (l.size() != r.size()) {
         return false;
      }
      for (int i = 0; i < l.size(); i++) {
         if (!matches(l.get(i), r.get(i))) {
            return false;
         }
      }
      return true;
   }

   /**
    * A singular field is compared through its last decoded value (protobuf readers resolve
    * duplicate occurrences last-wins); an absent field matches the type default, exactly as a
    * reader surfaces it.
    */
   private static boolean singularValuesEqual(FieldDescriptor fd, List<Object> lv, List<Object> rv) {
      Object a = lv.isEmpty() ? null : lv.get(lv.size() - 1);
      Object b = rv.isEmpty() ? null : rv.get(rv.size() - 1);
      if (a != null && b != null) {
         return matches(a, b);
      }
      return a == null && b == null || isDefaultValue(fd, a != null ? a : b);
   }

   /**
    * Is the value the default of the field's declared type, so that it is indistinguishable from
    * an absent field to a protobuf reader? A proto2 optional field that declares a default reads as
    * that value when absent, so only the declared default matches in that case. For enums without a
    * declared default the first declared value is the proto2 default.
    */
   private static boolean isDefaultValue(FieldDescriptor fd, Object value) {
      if (value == null) {
         return true;
      }
      Object declaredDefault = fd.getDefaultValue();
      if (declaredDefault != null) {
         return matches(value, declaredDefault);
      }
      return switch (fd.getType()) {
         case INT32, SINT32, UINT32, FIXED32, SFIXED32, INT64, SINT64, UINT64, FIXED64, SFIXED64 ->
               ((Number) value).longValue() == 0;
         case FLOAT, DOUBLE -> ((Number) value).doubleValue() == 0.0;
         case BOOL -> !((Boolean) value);
         case STRING -> ((String) value).isEmpty();
         case BYTES -> ((byte[]) value).length == 0;
         case ENUM -> fd.getEnumType().getValues().get(0).getNumber() == ((Number) value).intValue();
         default -> false;
      };
   }

   /**
    * Removes the given value from the field: every matching original occurrence is skipped during
    * emission, and every equal pending appended (or materialized) value is dropped. If the field has no
    * matching occurrences and no matching pending values, this is a no-op.
    *
    * @param value the value to remove (compared in converted form; message values are compared
    *              structurally when a serialization context is available, otherwise by encoded content)
    */
   public void removeValue(FieldDescriptor fd, Object value) throws IOException {
      requireField(fd);
      removeValue(fd, convert(fd, value), !(value instanceof byte[]));
   }

   /**
    * Removes an already converted value. {@code structural} selects structural comparison for message
    * values: it is true when the caller supplied a Java value rather than raw encoded bytes.
    */
   private void removeValue(FieldDescriptor fd, Object converted, boolean structural) throws IOException {
      if (converted == null) {
         return;
      }
      FieldEdit edit = edits.get(fd.getNumber());
      if (isMessage(fd)) {
         // message occurrences are tracked by occurrence index, so a pending override can never hide
         // a removal (a removal always wins over an earlier dotted-path edit of the same occurrence)
         List<Integer> matched = edit == null || !edit.replaced
               ? matchingMessageOccurrences(fd, edit, (byte[]) converted, structural)
               : List.of();
         boolean pending = false;
         if (edit != null) {
            pending = removePendingValues(edit,
                  candidate -> replacementValueMatches(fd, candidate, converted, structural));
            pending |= removeAllMatching(fd, edit.created, converted, structural);
         }
         if (matched.isEmpty() && !pending) {
            return;
         }
         if (edit == null) {
            edit = editFor(fd);
         }
         invalidateNested(fd);
         if (edit.deleted) return;
         for (Integer occurrence : matched) {
            edit.removedOccurrences.add(occurrence);
            edit.occurrenceOverrides.remove(occurrence);
         }
         return;
      }
      // non-message field: removals are value based and are applied per decoded value at emission,
      // which also supports partially removing a packed occurrence.
      if (!matchesAnyScalarOccurrence(fd, edit, converted)) {
         return;
      }
      if (edit == null) {
         edit = editFor(fd);
      }
      invalidateNested(fd);
      // scrub pending additions even when the field is deleted: values may have been appended
      // after the field was cleared
      removeAllMatching(edit.add, converted);
      if (edit.deleted) return;
      if (!edit.replaced && matchesOriginalScalarOccurrence(fd, converted)) {
         edit.remove.add(converted);
      }
      pruneInertEdit(fd, edit);
   }

   /**
    * Drops the edit entry when it can no longer affect the output: a field that is not deleted,
    * has no pending values of any kind and has no original occurrences has nothing to suppress,
    * nothing to re-encode and nothing for its removal list to match. Mirrors the no-op cleanup
    * of {@link #setValues}, so for example adding and then removing a value of an absent field
    * leaves the editor unchanged.
    */
   private void pruneInertEdit(FieldDescriptor fd, FieldEdit edit) {
      if (!edit.deleted && edit.add.isEmpty() && edit.created.isEmpty()
            && edit.occurrenceOverrides.isEmpty() && edit.removedOccurrences.isEmpty()
            && getCount(fd) == 0) {
         edits.remove(fd.getNumber());
      }
   }

   /**
    * Removes all original occurrences of the given field for which the given test returns
    * {@code true}, applied to the decoded value of each occurrence. The predicate sees the
    * original occurrences, not pending edits. Pending appended and materialized values are dropped
    * as well: those are tested in their converted form (message values as encoded bytes).
    */
   public void removeMatching(FieldDescriptor fd, Predicate<Object> test) throws IOException {
      Objects.requireNonNull(test, "test cannot be null");
      requireField(fd);
      requireNotMap(fd);
      FieldEdit edit = edits.get(fd.getNumber());
      if (isMessage(fd)) {
         boolean replaced = edit != null && edit.replaced;
         List<Integer> matching = new ArrayList<>();
         if (!replaced) {
            int occurrence = 0;
            for (int i = 0; i < fieldCount; i++) {
               if (fieldNumbers[i] == fd.getNumber() && isWireCompatible(fd, wireTypes[i])) {
                  if (edit == null || !edit.removedOccurrences.contains(occurrence)) {
                     if (test.test(readDelimitedBytes(bytes, starts[i], ends[i]))) {
                        matching.add(occurrence);
                     }
                  }
                  occurrence++;
               }
            }
         }
         boolean pending = false;
         if (edit != null) {
            pending = removePendingValues(edit, test);
            pending |= edit.created.removeIf(test);
         }
         if (matching.isEmpty() && !pending) {
            return;
         }
         if (edit == null) {
            edit = editFor(fd);
         }
         invalidateNested(fd);
         if (edit.deleted) return;
         if (!replaced) {
            for (Integer occurrence : matching) {
               edit.removedOccurrences.add(occurrence);
               edit.occurrenceOverrides.remove(occurrence);
            }
         }
         return;
      }
      List<Object> matching = new ArrayList<>();
      for (int i = 0; i < fieldCount; i++) {
         if (fieldNumbers[i] == fd.getNumber() && isWireCompatible(fd, wireTypes[i])) {
            for (Object decoded : decodeValues(fd, bytes, starts[i], ends[i])) {
               if (test.test(decoded)) {
                  matching.add(decoded);
               }
            }
         }
      }
      if (edit == null) {
         if (matching.isEmpty()) return; // nothing to remove, original or pending
         edit = editFor(fd);
      }
      invalidateNested(fd);
      // scrub pending additions even when the field is deleted: values may have been appended after
      // the field was cleared
      edit.add.removeIf(test);
      if (edit.deleted) return;
      if (!edit.replaced) {
         matching.forEach(edit.remove::add);
      }
      pruneInertEdit(fd, edit);
   }

   /**
    * Applies a {@link ProtobufFieldUpdater.UpdateOperation} (SET/ADD/REMOVE on a dotted path) to this
    * editor. A dotted path edits the first occurrence of each repeated intermediate field — including
    * a value appended by an earlier {@link #addField(FieldDescriptor, Object)} — while sibling
    * occurrences are preserved. A SET on an absent intermediate chain creates the chain, unless it is
    * set to an empty value (which is a no-op); ADD and REMOVE on an absent chain are no-ops. Paths
    * longer than {@value #MAX_PATH_DEPTH} segments are rejected, to prevent unbounded recursion on
    * hostile input.
    * <p>
    * A later operation that reverts an earlier dotted-path edit (for example a SET followed by a
    * REMOVE of the same leaf) is reflected in the output: the parent occurrence is refreshed from the
    * reverted nested state, and a chain created solely by the reverted edit is dropped entirely.
    *
    * @throws IOException if the operation cannot be applied
    */
   public void apply(ProtobufFieldUpdater.UpdateOperation op) throws IOException {
      Objects.requireNonNull(op, "op cannot be null");
      if (op.propertyPath().length > MAX_PATH_DEPTH) {
         throw new IllegalArgumentException("Property path exceeds the maximum depth of " + MAX_PATH_DEPTH);
      }
      applyPath(op, 0);
   }

   /**
    * @return true if at least one field of this message was edited
    */
   public boolean hasChanges() {
      for (FieldEdit edit : edits.values()) {
         if (!edit.neutral()) return true;
      }
      return false;
   }

   /**
    * Emits the spliced message bytes: untouched field spans copied verbatim, modified fields
    * re-encoded, unknown fields preserved, original field order maintained.
    */
   public byte[] toByteArray() throws IOException {
      RandomAccessOutputStream out = RandomAccessOutputStream.withCapacity(bytes.length + 32);
      emitTo(out);
      return out.toByteArray();
   }

   /**
    * Emits the spliced message bytes into the given output stream.
    */
   public void writeTo(RandomAccessOutputStream out) throws IOException {
      emitTo(out);
   }

   // ------------------------------------------------------------------

   private void applyPath(ProtobufFieldUpdater.UpdateOperation op, int idx) throws IOException {
      String[] path = op.propertyPath();
      FieldDescriptor fd = descriptor.findFieldByName(path[idx]);
      if (fd == null) {
         throw new IllegalArgumentException("Unknown field '" + path[idx] + "' in message " + descriptor.getFullName());
      }
      requireNotMap(fd);
      if (idx < path.length - 1) {
         if (!isMessage(fd)) {
            throw new IllegalArgumentException("Field '" + path[idx] + "' is not a message type, cannot traverse into it");
         }
         ProtobufMessageEditor nested = nestedEditors.get(fd.getNumber());
         int writebackOccurrence = nestedWritebackOccurrences.getOrDefault(fd.getNumber(), 0);
         if (nested != null && !hasEffectiveOccurrence(fd)) {
            // a cached editor can outlive the chain it was created over (an empty SET on an absent
            // chain leaves one behind): ADD and REMOVE must remain no-ops on an absent chain, and a
            // SET must start from an empty message rather than from the stale editor
            if (op.type() != ProtobufFieldUpdater.OperationType.SET) {
               return;
            }
            invalidateNested(fd);
            nested = null;
         }
         if (nested == null) {
            byte[] nestedBytes = null;
            FieldEdit edit = edits.get(fd.getNumber());
            int originalCount = getCount(fd);
            int createdBase = originalCount;
            int addBase = originalCount + (edit == null ? 0 : edit.created.size());
            if (edit != null && edit.replaced && !edit.add.isEmpty() && edit.add.get(0) instanceof byte[] b) {
               // source the nested view from the pending replacement, if the field was directly set
               nestedBytes = b;
               writebackOccurrence = 0; // indexes into the replacement values
            } else if (edit != null && edit.deleted) {
               if (!edit.created.isEmpty() && edit.created.get(0) instanceof byte[] b) {
                  // a synthetic occurrence created by an earlier dotted edit (the field has no
                  // original occurrence): keep accumulating on it
                  nestedBytes = b;
                  writebackOccurrence = createdBase;
               } else if (!edit.add.isEmpty() && edit.add.get(0) instanceof byte[] b) {
                  // the field was removed and a value was appended afterwards: that pending value is
                  // the current state, so a dotted edit must update it rather than create a new one
                  nestedBytes = b;
                  writebackOccurrence = addBase;
               } else if (op.type() == ProtobufFieldUpdater.OperationType.SET) {
                  // a pending deletion: a later dotted SET starts fresh, it must not resurrect old
                  // bytes. For ADD and REMOVE the chain stays absent, and the guard below turns the
                  // operation into a no-op.
                  nestedBytes = new byte[0];
                  writebackOccurrence = 0;
               }
            } else {
               // target the first occurrence that survives pending removals, so a dotted edit
               // never resurrects a value the caller removed. When the field was wholesale
               // replaced, the effective occurrences are exactly the pending replacement values:
               // if they were all removed, the chain is absent and must not fall back to the
               // original occurrences, which the replacement suppresses.
               int surviving = edit != null && edit.replaced ? -1 : firstSurvivingOccurrence(fd);
               if (surviving >= 0) {
                  // prefer the pending per-occurrence state (the result of an earlier dotted
                  // edit) over the original bytes, so earlier edits are never silently discarded
                  writebackOccurrence = surviving;
                  int span = compatibleSpanIndex(fd, surviving);
                  nestedBytes = effectiveMessageBytes(fd, edit, surviving, span);
               } else if (edit != null && !edit.created.isEmpty() && edit.created.get(0) instanceof byte[] b) {
                  // a synthetic occurrence created by an earlier dotted edit of a missing message
                  nestedBytes = b;
                  writebackOccurrence = createdBase;
               } else if (edit != null && !edit.add.isEmpty() && edit.add.get(0) instanceof byte[] b) {
                  // no original occurrence at all, but a value was appended before this edit: the
                  // pending added occurrence is the first occurrence, so edit that one
                  nestedBytes = b;
                  writebackOccurrence = addBase;
               }
            }
            if (nestedBytes == null) {
               // absent chain: only SET creates the intermediate message; ADD and REMOVE are no-ops
               if (op.type() != ProtobufFieldUpdater.OperationType.SET) {
                  return;
               }
               nestedBytes = new byte[0];
               // a wholesale replacement is addressed through the pending replacement values
               // (setOccurrence indexes them directly); anything else through the virtual
               // [originals, created, appended] occurrence sequence
               writebackOccurrence = edit != null && edit.replaced ? 0 : createdBase;
            }
            nested = new ProtobufMessageEditor(serCtx, fd.getMessageType(), nestedBytes);
            nestedEditors.put(fd.getNumber(), nested);
            nestedWritebackOccurrences.put(fd.getNumber(), writebackOccurrence);
         }
         nested.applyPath(op, idx + 1);
         byte[] updated = nested.toByteArray();
         if (nested.hasChanges() || !Arrays.equals(updated, currentWritebackBytes(fd, writebackOccurrence))) {
            // When this operation reverted an earlier nested edit, the parent still holds the result
            // of that earlier operation, so it must be refreshed from the nested editor, otherwise
            // the reverted operation would be silently discarded. The parent's current content is
            // compared rather than tracked through the pending edit state, because an earlier SET can
            // legitimately drop the occurrence override it restored (when the restored bytes equal
            // the original span).
            if (updated.length == 0 && isPathCreatedReplacement(fd, writebackOccurrence)) {
               // the value was recreated solely by an earlier dotted-path SET and the edit has been
               // reverted to empty: drop that occurrence rather than emitting an empty message
               dropPathCreatedReplacement(fd, writebackOccurrence);
            } else if (isSyntheticOccurrence(fd, writebackOccurrence) && updated.length == 0) {
               // the chain was created solely by an earlier dotted-path edit and no longer holds any
               // field: drop it rather than emitting an empty nested message
               dropSyntheticOccurrence(fd, writebackOccurrence);
            } else {
               setOccurrence(fd, writebackOccurrence, updated);
            }
         }
      } else {
         // convert all values up front, so a value that cannot be converted leaves the editor untouched
         List<Object> converted = new ArrayList<>();
         for (Object v : op.values()) {
            converted.add(convert(fd, v));
         }
         switch (op.type()) {
            case SET -> setValues(fd, converted);
            case ADD -> {
               for (Object v : converted) {
                  addField(fd, v);
               }
            }
            case REMOVE -> {
               List<Object> values = op.values();
               for (int i = 0; i < converted.size(); i++) {
                  Object original = values.get(i);
                  removeValue(fd, converted.get(i), !(original instanceof byte[]));
               }
            }
         }
      }
   }

   private void indexTopLevelFields(byte[] buf) throws IOException {
      SpanScanner s = new SpanScanner(buf);
      while (s.pos < s.end) {
         int start = s.pos;
         long tag = s.readTag();
         if (WireType.getTagWireType((int) tag) == WireType.WIRETYPE_START_GROUP) {
            s.scanGroupSpan((int) (tag >>> 3));
         } else {
            s.skipValue(tag);
         }
         addOccurrence((int) (tag >>> 3), (int) (tag & 7), start, s.pos);
      }
   }

   private void addOccurrence(int fieldNumber, int wireType, int start, int end) {
      if (fieldCount == fieldNumbers.length) {
         int newCap = fieldNumbers.length * 2;
         fieldNumbers = Arrays.copyOf(fieldNumbers, newCap);
         wireTypes = Arrays.copyOf(wireTypes, newCap);
         starts = Arrays.copyOf(starts, newCap);
         ends = Arrays.copyOf(ends, newCap);
      }
      fieldNumbers[fieldCount] = fieldNumber;
      wireTypes[fieldCount] = wireType;
      starts[fieldCount] = start;
      ends[fieldCount] = end;
      fieldCount++;
   }

   /**
    * An occurrence whose wire type is incompatible with the field's declared type is not valid
    * protobuf for that descriptor: readers treat it as unknown data. The editor mirrors that —
    * such occurrences are invisible to reads and edits, and are always passed through verbatim.
    */
   private static boolean isWireCompatible(FieldDescriptor fd, int wireType) {
      if (fd.getType().getWireType().value == wireType) {
         return true;
      }
      // a repeated packable scalar may be encoded packed, as one length-delimited occurrence
      return fd.isRepeated() && isPackable(fd.getType()) && wireType == WireType.WIRETYPE_LENGTH_DELIMITED;
   }

   private int findFirstCompatibleOccurrence(FieldDescriptor fd) {
      for (int i = 0; i < fieldCount; i++) {
         if (fieldNumbers[i] == fd.getNumber() && isWireCompatible(fd, wireTypes[i])) return i;
      }
      return -1;
   }

   /**
    * The span index of the n-th wire-compatible occurrence of the field, or -1 if absent.
    */
   private int compatibleSpanIndex(FieldDescriptor fd, int n) {
      int seen = 0;
      for (int i = 0; i < fieldCount; i++) {
         if (fieldNumbers[i] == fd.getNumber() && isWireCompatible(fd, wireTypes[i])) {
            if (seen++ == n) return i;
         }
      }
      return -1;
   }

   /**
    * The compatible-occurrence index of the first occurrence of the field that is not pending
    * removal, or -1 if none. A dotted-path edit targets the first surviving occurrence, so it
    * never resurrects a value the caller removed.
    */
   private int firstSurvivingOccurrence(FieldDescriptor fd) {
      FieldEdit edit = edits.get(fd.getNumber());
      int occurrence = 0;
      for (int i = 0; i < fieldCount; i++) {
         if (fieldNumbers[i] == fd.getNumber() && isWireCompatible(fd, wireTypes[i])) {
            if (edit == null || !edit.removedOccurrences.contains(occurrence)) {
               return occurrence;
            }
            occurrence++;
         }
      }
      return -1;
   }

   private void emitTo(RandomAccessOutputStream out) throws IOException {
      TagWriter writer = TagWriter.newInstance(serCtx, out);
      Set<Integer> replacementEmitted = new HashSet<>();
      Map<Integer, Integer> occurrenceIndex = new HashMap<>();
      for (int i = 0; i < fieldCount; i++) {
         int fn = fieldNumbers[i];
         FieldEdit edit = edits.get(fn);
         if (edit == null || edit.neutral()) {
            out.write(bytes, starts[i], ends[i] - starts[i]);
            continue;
         }
         // an occurrence whose wire type is incompatible with the declared type is unknown data:
         // preserve it verbatim and do not let it consume an occurrence index
         if (!isWireCompatible(edit.fd, wireTypes[i])) {
            out.write(bytes, starts[i], ends[i] - starts[i]);
            continue;
         }
         if (edit.deleted) {
            continue; // suppress the occurrence
         }
         if (edit.replaced) {
            if (!replacementEmitted.contains(fn)) {
               for (Object v : edit.add) {
                  writeValue(writer, edit.fd, v);
               }
               replacementEmitted.add(fn);
            }
            continue; // suppress this (and remaining) original occurrence(s)
         }
         int occurrence = occurrenceIndex.merge(fn, 1, Integer::sum) - 1;
         if (edit.removedOccurrences.contains(occurrence)) {
            // a per-occurrence removal (message fields): it always wins over a dotted-path override
            continue;
         }
         Object override = edit.occurrenceOverrides.get(occurrence);
         if (override != null) {
            // a per-occurrence replacement (dotted-path edit): re-encode, siblings pass through
            writeValue(writer, edit.fd, override);
            continue;
         }
         // remove/add state: compare this occurrence against the pending removals (all matching
         // occurrences are skipped; the pending list is not consumed). A packed occurrence holds
         // several values: if any of them matches, the surviving values are re-encoded (a packed
         // span cannot be partially copied verbatim); otherwise the span is preserved as-is.
         if (!edit.remove.isEmpty()) {
            List<Object> decoded = decodeValues(edit.fd, bytes, starts[i], ends[i]);
            List<Object> kept = new ArrayList<>();
            boolean anyMatch = false;
            for (Object v : decoded) {
               if (indexOfMatch(edit.remove, v) >= 0) {
                  anyMatch = true;
               } else {
                  kept.add(v);
               }
            }
            if (anyMatch) {
               for (Object v : kept) {
                  writeValue(writer, edit.fd, v);
               }
               continue; // skip the (partially) matching occurrence
            }
         }
         out.write(bytes, starts[i], ends[i] - starts[i]);
      }
      // Tail: pending appended values (also after a remove-all), synthetic occurrences created by
      // path edits of absent messages, and replacement values for fields that had no original occurrence.
      for (FieldEdit edit : edits.values()) {
         if (edit.neutral() || (edit.replaced && replacementEmitted.contains(edit.fd.getNumber()))) continue;
         for (Object v : edit.created) {
            writeValue(writer, edit.fd, v);
         }
         for (Object v : edit.add) {
            writeValue(writer, edit.fd, v);
         }
      }
      writer.flush();
   }

   /**
    * Replaces a single occurrence of the given field, leaving sibling occurrences untouched. Used
    * by the dotted-path apply logic to write back a edited nested message without dropping the
    * other occurrences of a repeated field. If the field has no original occurrence with the given
    * index, the value is appended (creating the field). When the field was wholesale replaced, the
    * occurrence indexes into the pending replacement values. A dotted-path SET of a removed field
    * recreates it with just the edited content: the later operation wins.
    */
   private void setOccurrence(FieldDescriptor fd, int occurrence, Object value) throws IOException {
      FieldEdit edit = editFor(fd);
      Object converted = convert(fd, value);
      if (edit.replaced) {
         edit.deleted = false;
         if (occurrence >= 0 && occurrence < edit.add.size()) {
            edit.add.set(occurrence, converted);
         } else {
            edit.add.add(converted);
            // the replacement occurrence was created by this dotted-path edit, not supplied
            // explicitly
            edit.pathCreatedReplacements.add(edit.add.size() - 1);
         }
         return;
      }
      int originalCount = getCount(fd);
      if (occurrence >= 0 && occurrence < originalCount) {
         if (edit.deleted) {
            // the field was removed; the dotted-path SET recreates it with the edited content only
            edit.replaced = true;
            edit.deleted = false;
            edit.removedOccurrences.clear();
            edit.remove.clear();
            edit.occurrenceOverrides.clear();
            edit.created.clear();
            edit.add.clear();
            edit.add.add(converted);
            edit.pathCreatedReplacements.add(0);
            return;
         }
         int span = compatibleSpanIndex(fd, occurrence);
         if (span >= 0 && converted instanceof byte[] updated
               && Arrays.equals(readDelimitedBytes(bytes, starts[span], ends[span]), updated)) {
            // the edit has been reverted to the original content: this occurrence is no longer an
            // override, so a fully reverted dotted-path edit leaves the editor untouched
            edit.occurrenceOverrides.remove(occurrence);
         } else {
            edit.occurrenceOverrides.put(occurrence, converted);
         }
         return;
      }
      // a pending occurrence: either a value appended by addField, or a synthetic occurrence created
      // by an earlier dotted-path edit of a missing message; successive edits replace it in place
      int virtualIndex = occurrence - originalCount;
      int createdCount = edit.created.size();
      if (virtualIndex >= 0 && virtualIndex < createdCount) {
         edit.created.set(virtualIndex, converted);
         return;
      }
      int addIndex = virtualIndex - createdCount;
      if (addIndex >= 0 && addIndex < edit.add.size()) {
         edit.add.set(addIndex, converted);
      } else {
         edit.created.add(converted);
      }
   }

   /**
    * Does the field have at least one occurrence in the effective (post-edit) message? A pending
    * deletion, an emptied replacement or per-occurrence removals can make a field absent even though
    * the original bytes still contain occurrences.
    */
   private boolean hasEffectiveOccurrence(FieldDescriptor fd) {
      FieldEdit edit = edits.get(fd.getNumber());
      if (edit == null) {
         return getCount(fd) > 0;
      }
      if (edit.replaced) {
         return !edit.add.isEmpty();
      }
      if (edit.deleted) {
         // the pending created/appended values are emitted even for a deleted field
         return !edit.created.isEmpty() || !edit.add.isEmpty();
      }
      if (!edit.created.isEmpty() || !edit.add.isEmpty()) {
         return true;
      }
      return firstSurvivingOccurrence(fd) >= 0;
   }

   /**
    * The bytes the parent currently holds for the given nested write-back target, or an empty array if
    * the target has no value. Comparing against this detects that a now-neutral nested editor was
    * reverted while its parent copy was completed or replaced by an earlier operation, without relying
    * on the presence of a pending {@code occurrenceOverride} (a revert to the original bytes removes
    * the override).
    */
   private byte[] currentWritebackBytes(FieldDescriptor fd, int occurrence) throws IOException {
      FieldEdit edit = edits.get(fd.getNumber());
      if (edit != null && edit.replaced) {
         // a wholesale replacement is addressed through the pending replacement values
         return occurrence >= 0 && occurrence < edit.add.size() ? (byte[]) edit.add.get(occurrence) : new byte[0];
      }
      int originalCount = getCount(fd);
      if (occurrence >= 0 && occurrence < originalCount) {
         int span = compatibleSpanIndex(fd, occurrence);
         return span < 0 ? new byte[0] : effectiveMessageBytes(fd, edit, occurrence, span);
      }
      if (edit == null) {
         return new byte[0];
      }
      int createdIndex = occurrence - originalCount;
      if (createdIndex >= 0 && createdIndex < edit.created.size()) {
         return (byte[]) edit.created.get(createdIndex);
      }
      int addIndex = createdIndex - edit.created.size();
      return addIndex >= 0 && addIndex < edit.add.size() ? (byte[]) edit.add.get(addIndex) : new byte[0];
   }

   /**
    * Is the given nested write-back target a wholesale replacement occurrence created by an earlier
    * dotted-path SET of a message with no surviving occurrence?
    */
   private boolean isPathCreatedReplacement(FieldDescriptor fd, int occurrence) {
      FieldEdit edit = edits.get(fd.getNumber());
      return edit != null && edit.replaced && edit.pathCreatedReplacements.contains(occurrence);
   }

   /**
    * Drops a replacement occurrence created solely by a dotted-path SET whose nested edit has been
    * reverted, so the reverted edit does not leave an empty message behind. Explicitly supplied or
    * appended siblings are preserved; when none remain, the original occurrences stay suppressed,
    * exactly as after the removal that preceded the recreated SET.
    */
   private void dropPathCreatedReplacement(FieldDescriptor fd, int occurrence) {
      FieldEdit edit = edits.get(fd.getNumber());
      edit.pathCreatedReplacements.remove(occurrence);
      edit.add.remove(occurrence);
      if (edit.add.isEmpty()) {
         edit.replaced = false;
         edit.deleted = true;
         edit.created.clear();
         edit.occurrenceOverrides.clear();
         edit.remove.clear();
         edit.removedOccurrences.clear();
         if (getCount(fd) == 0) {
            edits.remove(fd.getNumber());
         }
      } else {
         // the surviving replacement values shift down
         Set<Integer> shifted = new HashSet<>();
         for (Integer index : edit.pathCreatedReplacements) {
            shifted.add(index > occurrence ? index - 1 : index);
         }
         edit.pathCreatedReplacements.clear();
         edit.pathCreatedReplacements.addAll(shifted);
      }
      // the chain no longer exists in the parent: a later dotted-path edit must source from the
      // parent state again rather than from the cached nested editor
      invalidateNested(fd);
   }

   /**
    * Is the given nested write-back target a virtual occurrence created solely by an earlier
    * dotted-path edit of a message that had no occurrence of its own?
    */
   private boolean isSyntheticOccurrence(FieldDescriptor fd, int occurrence) {
      FieldEdit edit = edits.get(fd.getNumber());
      if (edit == null || edit.replaced) {
         return false;
      }
      int createdIndex = occurrence - getCount(fd);
      return createdIndex >= 0 && createdIndex < edit.created.size();
   }

   /**
    * Drops a synthetic occurrence whose nested edit has been reverted, so a reverted dotted-path edit
    * does not leave an empty message behind.
    */
   private void dropSyntheticOccurrence(FieldDescriptor fd, int occurrence) {
      FieldEdit edit = edits.get(fd.getNumber());
      edit.created.remove(occurrence - getCount(fd));
      // the chain no longer exists in the parent: a later dotted-path edit must source from the
      // parent state again rather than from the cached nested editor
      invalidateNested(fd);
      pruneInertEdit(fd, edit);
   }

   private FieldEdit editFor(FieldDescriptor fd) {
      requireField(fd);
      requireNotMap(fd);
      return edits.computeIfAbsent(fd.getNumber(), k -> new FieldEdit(fd));
   }

   /**
    * Rejects a field descriptor that does not belong to this editor's message. Without this check the
    * edit state is keyed only by field number, so a descriptor from another message with a colliding
    * number would silently read or overwrite the wrong field.
    */
   private void requireField(FieldDescriptor fd) {
      Objects.requireNonNull(fd, "fd cannot be null");
      if (fd.getContainingMessage() != descriptor) {
         throw new IllegalArgumentException("Field '" + fd.getFullName() + "' does not belong to message "
               + descriptor.getFullName());
      }
   }

   /**
    * A direct edit of the field invalidates any cached nested editor: a later dotted-path
    * operation must source from the new pending state, not from the stale original bytes.
    */
   private void invalidateNested(FieldDescriptor fd) {
      nestedEditors.remove(fd.getNumber());
      nestedWritebackOccurrences.remove(fd.getNumber());
   }

   /**
    * Map fields are not supported by the read/write paths: their entries have a different wire
    * layout than the field's declared value type, so decoding or replacing them wholesale would be
    * incorrect. Reject loudly instead.
    */
   private static void requireNotMap(FieldDescriptor fd) {
      if (fd.isMap() || fd.getType() == Type.MAP) {
         throw new IllegalArgumentException("Map fields are not supported: " + fd.getName());
      }
   }

   private static void requireMessageType(FieldDescriptor fd) {
      Objects.requireNonNull(fd, "fd cannot be null");
      if (!isMessage(fd)) {
         throw new IllegalArgumentException("Field '" + fd.getName() + "' is not a message type");
      }
   }

   private static boolean isMessage(FieldDescriptor fd) {
      return fd.getType() == Type.MESSAGE;
   }

   private static boolean matches(Object a, Object b) {
      if (a instanceof byte[] && b instanceof byte[]) {
         return Arrays.equals((byte[]) a, (byte[]) b);
      }
      return Objects.equals(a, b);
   }

   private static int indexOfMatch(List<Object> list, Object value) {
      for (int i = 0; i < list.size(); i++) {
         if (matches(list.get(i), value)) return i;
      }
      return -1;
   }

   private static boolean removeAllMatching(List<Object> list, Object value) {
      int size = list.size();
      list.removeIf(candidate -> matches(candidate, value));
      return list.size() != size;
   }

   /**
    * Removes every pending value that matches, using structural comparison for message values.
    */
   private boolean removeAllMatching(FieldDescriptor fd, List<Object> list, Object value, boolean structural) {
      return removeAllMatching(list, candidate -> replacementValueMatches(fd, candidate, value, structural));
   }

   private static boolean removeAllMatching(List<Object> list, Predicate<Object> test) {
      int size = list.size();
      list.removeIf(test);
      return list.size() != size;
   }

   /**
    * Does a pending value match the given (converted) value? Message values are compared
    * structurally when a serialization context is available, otherwise by encoded content.
    */
   private boolean replacementValueMatches(FieldDescriptor fd, Object candidate, Object value, boolean structural) {
      return isMessage(fd) && candidate instanceof byte[] a && value instanceof byte[] b
            ? matchesMessage(fd, a, b, structural)
            : matches(candidate, value);
   }

   /**
    * Removes the pending replacement values matching the given test, keeping the occurrence indexes
    * recorded in {@code pathCreatedReplacements} in sync.
    */
   private static boolean removePendingValues(FieldEdit edit, Predicate<Object> test) {
      int size = edit.add.size();
      if (size == 0) {
         return false;
      }
      List<Object> survivors = new ArrayList<>(size);
      Set<Integer> survivingPathCreated = new HashSet<>();
      for (int i = 0; i < size; i++) {
         Object candidate = edit.add.get(i);
         if (test.test(candidate)) {
            continue;
         }
         if (edit.pathCreatedReplacements.contains(i)) {
            survivingPathCreated.add(survivors.size());
         }
         survivors.add(candidate);
      }
      if (survivors.size() == size) {
         return false;
      }
      edit.add.clear();
      edit.add.addAll(survivors);
      edit.pathCreatedReplacements.clear();
      edit.pathCreatedReplacements.addAll(survivingPathCreated);
      return true;
   }

   private Object convert(FieldDescriptor fd, Object value) throws IOException {
      if (value == null) return null;
      return switch (fd.getType()) {
         case STRING -> value instanceof String s ? s : value.toString();
         case INT32, SINT32, UINT32, FIXED32, SFIXED32 ->
               value instanceof Number n ? n.intValue() : Integer.parseInt(value.toString());
         case INT64, SINT64, UINT64, FIXED64, SFIXED64 ->
               value instanceof Number n ? n.longValue() : Long.parseLong(value.toString());
         case FLOAT -> value instanceof Number n ? n.floatValue() : Float.parseFloat(value.toString());
         case DOUBLE -> value instanceof Number n ? n.doubleValue() : Double.parseDouble(value.toString());
         case BOOL -> value instanceof Boolean b ? b : Boolean.parseBoolean(value.toString());
         case ENUM -> {
            if (value instanceof Number n) yield n.intValue();
            EnumValueDescriptor enumValue = fd.getEnumType().findValueByName(value.toString());
            if (enumValue == null) {
               throw new IllegalArgumentException("Unknown enum value '" + value + "' for enum " + fd.getEnumType().getFullName());
            }
            yield enumValue.getNumber();
         }
         case BYTES -> {
            if (value instanceof byte[] b) yield b;
            throw new IllegalArgumentException("Cannot convert " + value.getClass() + " to bytes");
         }
         case MESSAGE -> {
            if (value instanceof byte[] b) yield b;
            if (serCtx == null) {
               throw new IllegalStateException("Marshalling a message value requires a serialization context");
            }
            // a message field accepts exactly its declared message type: marshalling a value of
            // any other protobuf type into it would silently corrupt the field
            BaseMarshaller<?> marshaller = serCtx.getMarshaller(value);
            String fieldTypeName = fd.getMessageType().getFullName();
            if (!fieldTypeName.equals(marshaller.getTypeName())) {
               throw new IllegalArgumentException("Cannot marshal a value of protobuf type " + marshaller.getTypeName()
                     + " into field '" + fd.getFullName() + "' of type " + fieldTypeName);
            }
            yield ProtobufUtil.toByteArray(serCtx, value);
         }
         case MAP -> throw new IllegalArgumentException("Map fields are not supported: " + fd.getName());
         default -> throw new IllegalArgumentException("Unsupported field type: " + fd.getType());
      };
   }

   private static void writeValue(TagWriter writer, FieldDescriptor fd, Object value) throws IOException {
      if (value == null) return;
      int number = fd.getNumber();
      switch (fd.getType()) {
         case STRING -> writer.writeString(number, (String) value);
         case INT32 -> writer.writeInt32(number, (Integer) value);
         case SINT32 -> writer.writeSInt32(number, (Integer) value);
         case UINT32 -> writer.writeUInt32(number, (Integer) value);
         case FIXED32 -> writer.writeFixed32(number, (Integer) value);
         case SFIXED32 -> writer.writeSFixed32(number, (Integer) value);
         case INT64 -> writer.writeInt64(number, (Long) value);
         case SINT64 -> writer.writeSInt64(number, (Long) value);
         case UINT64 -> writer.writeUInt64(number, (Long) value);
         case FIXED64 -> writer.writeFixed64(number, (Long) value);
         case SFIXED64 -> writer.writeSFixed64(number, (Long) value);
         case FLOAT -> writer.writeFloat(number, (Float) value);
         case DOUBLE -> writer.writeDouble(number, (Double) value);
         case BOOL -> writer.writeBool(number, (Boolean) value);
         case ENUM -> writer.writeEnum(number, (Integer) value);
         case BYTES -> writer.writeBytes(number, (byte[]) value);
         case MESSAGE -> writer.writeBytes(number, (byte[]) value);
         case MAP -> throw new IllegalArgumentException("Map fields are not supported: " + fd.getName());
         default -> throw new IOException("Unsupported field type for writing: " + fd.getType());
      }
   }

   // Decoding of field occurrences from their recorded spans.

   /**
    * Decodes the values of one recorded field span. A span normally holds a single value; a
    * repeated packable field may however be encoded in packed form, as one length-delimited
    * occurrence holding several scalars, in which case all of them are returned.
    */
   private static List<Object> decodeValues(FieldDescriptor fd, byte[] buf, int start, int end) throws IOException {
      SpanScanner s = new SpanScanner(buf, start, end);
      long tag = s.readTag();
      if ((int) (tag >>> 3) != fd.getNumber()) {
         throw new MalformedProtobufException("Field number mismatch while decoding field " + fd.getNumber());
      }
      if ((int) (tag & 7) == WireType.WIRETYPE_LENGTH_DELIMITED && fd.isRepeated() && isPackable(fd.getType())) {
         int length = readDelimitedLength(s);
         int limit = s.pos + length;
         List<Object> values = new ArrayList<>();
         while (s.pos < limit) {
            values.add(decodeScalar(fd, s));
         }
         if (s.pos != limit) {
            throw new MalformedProtobufException("Trailing bytes after decoding field " + fd.getNumber());
         }
         return values;
      }
      Object value = decodeScalar(fd, s);
      if (s.pos != s.end) {
         throw new MalformedProtobufException("Trailing bytes after decoding field " + fd.getNumber());
      }
      return List.of(value);
   }

   private static boolean isPackable(Type type) {
      return switch (type) {
         case INT32, SINT32, UINT32, INT64, SINT64, UINT64, FIXED32, SFIXED32, FIXED64, SFIXED64, FLOAT, DOUBLE, BOOL, ENUM -> true;
         default -> false;
      };
   }

   /**
    * Decodes one scalar/message value of the given type, without its tag.
    */
   private static Object decodeScalar(FieldDescriptor fd, SpanScanner s) throws IOException {
      return switch (fd.getType()) {
         case INT32 -> (int) s.readVarint64();
         case SINT32 -> decodeZigzag32(s.readVarint64());
         case UINT32 -> (int) s.readVarint64();
         case INT64 -> s.readVarint64();
         case SINT64 -> decodeZigzag64(s.readVarint64());
         case UINT64 -> s.readVarint64();
         case BOOL -> s.readVarint64() != 0;
         case ENUM -> (int) s.readVarint64();
         case FIXED32 -> s.readFixed32();
         case SFIXED32 -> s.readFixed32();
         case FLOAT -> Float.intBitsToFloat(s.readFixed32());
         case FIXED64 -> s.readFixed64();
         case SFIXED64 -> s.readFixed64();
         case DOUBLE -> Double.longBitsToDouble(s.readFixed64());
         case STRING -> readDelimitedString(s);
         case BYTES -> readDelimitedBytes(s);
         case MESSAGE -> readDelimitedBytes(s);
         case MAP -> throw new IllegalArgumentException("Map fields are not supported: " + fd.getName());
         default -> throw new MalformedProtobufException("Unsupported field type " + fd.getType());
      };
   }

   private static int decodeZigzag32(long v) {
      return (int) ((v >>> 1) ^ -(v & 1));
   }

   private static long decodeZigzag64(long v) {
      return (v >>> 1) ^ -(v & 1);
   }

   private static int readDelimitedLength(SpanScanner s) throws IOException {
      long length = s.readVarint64();
      if (length < 0 || length > s.end - s.pos) {
         throw new MalformedProtobufException("Truncated length-delimited value");
      }
      return (int) length;
   }

   private static String readDelimitedString(SpanScanner s) throws IOException {
      int length = readDelimitedLength(s);
      String value = new String(s.buf, s.pos, length, StandardCharsets.UTF_8);
      s.pos += length;
      return value;
   }

   private static byte[] readDelimitedBytes(SpanScanner s) throws IOException {
      int length = readDelimitedLength(s);
      byte[] value = Arrays.copyOfRange(s.buf, s.pos, s.pos + length);
      s.pos += length;
      return value;
   }

   private static byte[] readDelimitedBytes(byte[] buf, int start, int end) throws IOException {
      SpanScanner s = new SpanScanner(buf, start, end);
      s.readTag();
      return readDelimitedBytes(s);
   }

   @SuppressWarnings("unchecked")
   private Object materialize(String typeName, byte[] nestedBytes) throws IOException {
      if (serCtx == null) {
         throw new IllegalStateException("Reading a message value requires a serialization context");
      }
      BaseMarshaller<?> marshaller = serCtx.getMarshaller(typeName);
      if (marshaller == null) {
         throw new IllegalStateException("No marshaller registered for type " + typeName);
      }
      return ProtobufUtil.fromByteArray(serCtx, nestedBytes, (Class<Object>) marshaller.getJavaClass());
   }

   // Per-field edit state.
   // - replaced: the output consists exactly of `add` (original occurrences are suppressed);
   // - deleted: the field is removed entirely;
   // - removedOccurrences: per-occurrence removals of message fields, keyed by the zero-based index
   //   of the original occurrence in wire order. Index based so a removal always wins over an
   //   occurrenceOverrides entry recorded by an earlier dotted-path edit;
   // - remove: values to exclude from the original occurrences of non-message fields (compared per
   //   occurrence at emission, which also supports partially removing a packed occurrence);
   // - add: values to append at the end of the message (or the whole output when replaced);
   // - occurrenceOverrides: per-occurrence replacements (dotted-path edits of nested messages),
   //   keyed by the zero-based index of the original occurrence in wire order; sibling occurrences
   //   are passed through verbatim;
   // - created: synthetic occurrences for path edits of absent messages, keyed by the occurrence
   //   index beyond the original count;
   // - pathCreatedReplacements: indexes into `add` of replacement occurrences created by a
   //   dotted-path SET of a message with no surviving occurrence, so reverting such an edit can drop
   //   the recreated occurrence while keeping explicitly supplied or appended siblings.
   // Emission is pure with respect to this state, so the editor can be emitted repeatedly.
   private static final class FieldEdit {
      final FieldDescriptor fd;
      boolean replaced;
      boolean deleted;
      final Set<Integer> removedOccurrences = new HashSet<>();
      final List<Object> remove = new ArrayList<>();
      final List<Object> add = new ArrayList<>();
      final Map<Integer, Object> occurrenceOverrides = new LinkedHashMap<>();
      final List<Object> created = new ArrayList<>();
      // indexes into `add` of replacement occurrences created solely by a dotted-path SET, so
      // reverting the creating edit may drop just those occurrences
      final Set<Integer> pathCreatedReplacements = new HashSet<>();

      FieldEdit(FieldDescriptor fd) {
         this.fd = fd;
      }

      boolean neutral() {
         return !replaced && !deleted && removedOccurrences.isEmpty() && remove.isEmpty() && add.isEmpty()
               && occurrenceOverrides.isEmpty() && created.isEmpty();
      }
   }

   /**
    * Minimal protobuf wire-format scanner used to record field spans and decode single field values.
    * Deliberately self-contained (no {@link TagReader} dependency) so the editor does not require a
    * serialization context for indexing and reads.
    */
   private static final class SpanScanner {
      final byte[] buf;
      int pos;
      final int end;

      SpanScanner(byte[] buf) {
         this(buf, 0, buf.length);
      }

      SpanScanner(byte[] buf, int pos, int end) {
         this.buf = buf;
         this.pos = pos;
         this.end = end;
      }

      /**
       * Reads a tag varint, validating the field number and wire type.
       */
      long readTag() throws IOException {
         long tag = readVarint64();
         if (tag < 0 || tag > 0xFFFFFFFFL) {
            // a tag is an unsigned 32-bit value; a wider varint must not be truncated, because the
            // truncated bits would masquerade as a low field number
            throw new MalformedProtobufException("Found a protobuf tag (" + tag + ") greater than the largest allowed value");
         }
         int fieldNumber = (int) (tag >>> 3);
         int wireType = (int) (tag & 7);
         if (fieldNumber < 1 || fieldNumber > MAX_FIELD_NUMBER) {
            throw new MalformedProtobufException("Found an invalid protobuf tag (" + tag + ") having an out-of-range field number");
         }
         if (wireType > 5) {
            throw new MalformedProtobufException("Found a protobuf tag with invalid wire type : " + tag);
         }
         return tag;
      }

      long readVarint64() throws IOException {
         long value = 0;
         for (int i = 0; i < 64; i += 7) {
            if (pos >= end) {
               throw new MalformedProtobufException("Truncated varint");
            }
            byte b = buf[pos++];
            if (i == 63 && (b & 0x7E) != 0) {
               // the tenth byte carries only the most significant bit; any higher payload bit would
               // be shifted out beyond 64 bits and silently wrap the value
               throw new MalformedProtobufException("Malformed varint");
            }
            value |= (long) (b & 0x7F) << i;
            if (b >= 0) {
               return value;
            }
         }
         throw new MalformedProtobufException("Malformed varint");
      }

      int readFixed32() throws IOException {
         if ((long) pos + 4 > end) {
            throw new MalformedProtobufException("Truncated fixed32 value");
         }
         int value = (buf[pos] & 0xFF)
               | ((buf[pos + 1] & 0xFF) << 8)
               | ((buf[pos + 2] & 0xFF) << 16)
               | ((buf[pos + 3] & 0xFF) << 24);
         pos += 4;
         return value;
      }

      long readFixed64() throws IOException {
         if ((long) pos + 8 > end) {
            throw new MalformedProtobufException("Truncated fixed64 value");
         }
         long value = 0;
         for (int i = 0; i < 8; i++) {
            value |= (long) (buf[pos + i] & 0xFF) << (8 * i);
         }
         pos += 8;
         return value;
      }

      /**
       * Skips the value portion of a tag whose header has already been consumed.
       */
      void skipValue(long tag) throws IOException {
         switch ((int) (tag & 7)) {
            case 0 -> readVarint64();
            case 1 -> skipRaw(8);
            case 5 -> skipRaw(4);
            case 2 -> skipRaw(readVarint64());
            default -> throw new MalformedProtobufException("Invalid wire type in tag " + tag);
         }
      }

      void skipRaw(long n) throws IOException {
         if (n < 0 || n > end - pos) {
            throw new MalformedProtobufException("Truncated message");
         }
         pos += (int) n;
      }

      /**
       * Skips the body of a group whose opening tag has already been consumed; stops after the
       * matching closing END_GROUP tag.
       */
      void scanGroupSpan(int openFieldNumber) throws IOException {
         int depth = 1;
         int[] openGroups = new int[8];
         openGroups[0] = openFieldNumber;
         while (depth > 0) {
            if (pos >= end) {
               throw new MalformedProtobufException("Unterminated group");
            }
            long tag = readTag();
            int wireType = (int) (tag & 7);
            if (wireType == 3) {
               if (depth == openGroups.length) {
                  openGroups = Arrays.copyOf(openGroups, openGroups.length * 2);
               }
               openGroups[depth] = (int) (tag >>> 3);
               depth++;
            } else if (wireType == 4) {
               depth--;
               if ((int) (tag >>> 3) != openGroups[depth]) {
                  throw new MalformedProtobufException("Mismatched END_GROUP tag: field " + (tag >>> 3)
                        + " does not match the open group field " + openGroups[depth]);
               }
            } else {
               skipValue(tag);
            }
         }
      }
   }
}
