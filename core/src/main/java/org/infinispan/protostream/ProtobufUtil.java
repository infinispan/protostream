package org.infinispan.protostream;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import org.infinispan.protostream.config.Configuration;
import org.infinispan.protostream.descriptors.FileDescriptor;
import org.infinispan.protostream.impl.JsonUtils;
import org.infinispan.protostream.impl.SerializationContextImpl;
import org.infinispan.protostream.impl.TagReaderImpl;
import org.infinispan.protostream.impl.TagWriterImpl;
import org.infinispan.protostream.impl.parser.ProtostreamProtoParser;

/**
 * This is the entry point to the ProtoStream library. This class provides methods to write and read Java objects
 * to/from a Protobuf encoded data stream. Also provides conversion to and from canonical JSON.
 *
 * @author anistor@redhat.com
 * @since 1.0
 */
public final class ProtobufUtil {

   public static final int DEFAULT_STREAM_BUFFER_SIZE = 4096;

   public static final int DEFAULT_ARRAY_BUFFER_SIZE = 512;

   private ProtobufUtil() {
   }

   /**
    * The largest valid protobuf field number, 2^29 - 1.
    */
   private static final int MAX_FIELD_NUMBER = (1 << 29) - 1;

   public static SerializationContext newSerializationContext() {
      return newSerializationContext(Configuration.builder().build());
   }

   public static SerializationContext newSerializationContext(Configuration configuration) {
      SerializationContextImpl serializationContext = new SerializationContextImpl(configuration);

      try {
         // always register message-wrapping.proto
         serializationContext.registerProtoFiles(FileDescriptorSource.fromResources(WrappedMessage.PROTO_FILE));
      } catch (IOException | DescriptorParserException e) {
         throw new RuntimeException("Failed to initialize serialization context", e);
      }

      serializationContext.registerMarshaller(WrappedMessage.MARSHALLER);

      return serializationContext;
   }

   /**
    * Parses a set of .proto files but does not resolve type dependencies and does not detect semantic errors like
    * duplicate type definitions. If the {@link FileDescriptorSource} parameter does not include a progress callback
    * parsing will stop on first encountered error. If a callback exists all files will be processed; only one error per
    * file is reported and parsing will continue with the next file.
    *
    * @param configuration the {@link Configuration} to use
    * @param source the {@link FileDescriptorSource} containing the .proto files to parse
    * @return a map of successfully parsed {@link FileDescriptor} objects keyed by their names
    * @throws DescriptorParserException if parsing errors were encountered and no progress callback was specified in the
    *                                   {@link FileDescriptorSource}
    */
   public static Map<String, FileDescriptor> parseProtoFiles(Configuration configuration, FileDescriptorSource source) throws DescriptorParserException {
      return new ProtostreamProtoParser(configuration).parse(source);
   }

   public static <A> int computeMessageSize(ImmutableSerializationContext ctx, A t) throws IOException {
      TagWriter out = TagWriter.newInstance(ctx);
      write(ctx, out, t);
      return out.getWrittenBytes();
   }

   public static <A> int estimateSize(ImmutableSerializationContext ctx, A t) throws IOException {
      TagWriter out = TagWriter.newInstanceSizeEstimate(ctx);
      write(ctx, out, t);
      return out.getWrittenBytes();
   }

   public static <A> int computeWrappedMessageSize(ImmutableSerializationContext ctx, A t) throws IOException {
      TagWriter out = TagWriter.newInstance(ctx);
      WrappedMessage.write(ctx, out, t);
      return out.getWrittenBytes();
   }

   public static <A> int estimateMessageSize(ImmutableSerializationContext ctx, A t) throws IOException {
      TagWriter out = TagWriter.newInstanceSizeEstimate(ctx);
      WrappedMessage.write(ctx, out, t);
      return out.getWrittenBytes();
   }

   private static <A> void write(ImmutableSerializationContext ctx, TagWriter out, A t) throws IOException {
      Objects.requireNonNull(t, "Object to marshall cannot be null");
      BaseMarshallerDelegate<A> marshallerDelegate = ((SerializationContextImpl) ctx).getMarshallerDelegate(t);
      marshallerDelegate.marshall((ProtobufTagMarshaller.WriteContext) out, null, t);
      out.flush();
   }

   public static void writeTo(ImmutableSerializationContext ctx, RandomAccessOutputStream out, Object t) throws IOException {
      write(ctx, TagWriter.newInstance(ctx, out), t);
   }

   public static void writeTo(ImmutableSerializationContext ctx, OutputStream out, Object t) throws IOException {
      TagWriter writer = out instanceof RandomAccessOutputStream raos ? TagWriter.newInstance(ctx, raos) : TagWriter.newInstance(ctx, out);
      write(ctx, writer, t);
   }

   public static byte[] toByteArray(ImmutableSerializationContext ctx, Object t) throws IOException {
      RandomAccessOutputStream baos = RandomAccessOutputStream.withCapacity(DEFAULT_ARRAY_BUFFER_SIZE);
      writeTo(ctx, baos, t);
      return baos.toByteArray();
   }

   public static ByteBuffer toByteBuffer(ImmutableSerializationContext ctx, Object t) throws IOException {
      RandomAccessOutputStream baos = RandomAccessOutputStream.withCapacity(DEFAULT_ARRAY_BUFFER_SIZE);
      writeTo(ctx, baos, t);
      return baos.getByteBuffer();
   }

   private static <A> A readFrom(TagReader in, Class<A> clazz) throws IOException {
      if (clazz.isEnum()) {
         throw new IllegalArgumentException("The Class argument must not be an Enum");
      }
      TagReaderImpl inImpl = (TagReaderImpl) in;
      BaseMarshallerDelegate<A> marshallerDelegate = inImpl.getSerializationContext().getMarshallerDelegate(clazz);
      return marshallerDelegate.unmarshall(inImpl, null);
   }

   /**
    * @deprecated Please use {@link #readFrom(ImmutableSerializationContext, InputStream, int, Class)} instead
    * as we need to know how many bytes in the stream to read from
    */
   @Deprecated
   public static <A> A readFrom(ImmutableSerializationContext ctx, InputStream in, Class<A> clazz) throws IOException {
      return readFrom(TagReaderImpl.newInstance(ctx, in), clazz);
   }

   public static <A> A readFrom(ImmutableSerializationContext ctx, InputStream in, int length, Class<A> clazz) throws IOException {
      return readFrom(TagReader.newInstance(ctx, in, length), clazz);
   }

   public static <A> A fromByteArray(ImmutableSerializationContext ctx, byte[] bytes, Class<A> clazz) throws IOException {
      return readFrom(TagReader.newInstance(ctx, bytes), clazz);
   }

   //todo [anistor] what happens with remaining unconsumed trailing bytes after offset+length, here and in general? signal an error, a warning, or ignore?
   public static <A> A fromByteArray(ImmutableSerializationContext ctx, byte[] bytes, int offset, int length, Class<A> clazz) throws IOException {
      return readFrom(TagReader.newInstance(ctx, bytes, offset, length), clazz);
   }

   public static <A> A fromByteBuffer(ImmutableSerializationContext ctx, ByteBuffer byteBuffer, Class<A> clazz) throws IOException {
      return readFrom(TagReader.newInstance(ctx, byteBuffer), clazz);
   }

   /**
    * Parses a top-level message that was wrapped according to the org.infinispan.protostream.WrappedMessage proto
    * definition.
    *
    * @param ctx   the serialization context
    * @param bytes the array of bytes to parse
    * @return the unwrapped object
    * @throws IOException in case parsing fails
    */
   public static <A> A fromWrappedByteArray(ImmutableSerializationContext ctx, byte[] bytes) throws IOException {
      return fromWrappedByteArray(ctx, bytes, 0, bytes.length);
   }

   public static <A> A fromWrappedByteArray(ImmutableSerializationContext ctx, byte[] bytes, int offset, int length) throws IOException {
      return WrappedMessage.read(ctx, TagReader.newInstance(ctx, bytes, offset, length));
   }

   public static <A> A fromWrappedByteBuffer(ImmutableSerializationContext ctx, ByteBuffer byteBuffer) throws IOException {
      return WrappedMessage.read(ctx, TagReader.newInstance(ctx, byteBuffer));
   }

   /**
    * @deprecated Please use {@link #fromWrappedStream(ImmutableSerializationContext, InputStream, int)} instead
    * as we need to know how many bytes in the stream to read from
    */
   @Deprecated
   public static <A> A fromWrappedStream(ImmutableSerializationContext ctx, InputStream in) throws IOException {
      return WrappedMessage.read(ctx, TagReaderImpl.newInstance(ctx, in));
   }

   public static <A> A fromWrappedStream(ImmutableSerializationContext ctx, InputStream in, int exactSize) throws IOException {
      return WrappedMessage.read(ctx, TagReader.newInstance(ctx, in, exactSize));
   }


   //todo [anistor] should make it possible to plug in a custom wrapping strategy instead of the default one
   public static byte[] toWrappedByteArray(ImmutableSerializationContext ctx, Object t) throws IOException {
      return toWrappedByteArray(ctx, t, DEFAULT_ARRAY_BUFFER_SIZE);
   }

   public static byte[] toWrappedByteArray(ImmutableSerializationContext ctx, Object t, int bufferSize) throws IOException {
      RandomAccessOutputStream baos = RandomAccessOutputStream.withCapacity(bufferSize);
      WrappedMessage.write(ctx, TagWriter.newInstance(ctx, baos), t);
      return baos.toByteArray();
   }

   public static ByteBuffer toWrappedByteBuffer(ImmutableSerializationContext ctx, Object t) throws IOException {
      RandomAccessOutputStream baos = RandomAccessOutputStream.withCapacity(DEFAULT_ARRAY_BUFFER_SIZE);
      WrappedMessage.write(ctx, TagWriter.newInstance(ctx, baos), t);
      return baos.getByteBuffer();
   }

   public static void toWrappedStream(ImmutableSerializationContext ctx, RandomAccessOutputStream out, Object t) throws IOException {
      WrappedMessage.write(ctx, TagWriter.newInstance(ctx, out), t);
   }

   public static void toWrappedStream(ImmutableSerializationContext ctx, OutputStream out, Object t) throws IOException {
      TagWriter writer = out instanceof RandomAccessOutputStream raos ? TagWriter.newInstance(ctx, raos) : TagWriter.newInstance(ctx, out);
      WrappedMessage.write(ctx, writer, t);
   }

   /**
    * The inner message of an envelope wrapped according to the {@link WrappedMessage} proto definition.
    * <p>
    * Only envelopes that wrap a message value are represented: an envelope that wraps a scalar, an
    * enum, a null or a container is not a wrapped message, and {@link #trySplitWrappedMessage(byte[])}
    * reports it as absent instead. The message bytes are copied on construction and on access, so the
    * parts are immutable and the record's {@link #equals(Object)}, {@link #hashCode()} and
    * {@link #toString()} use value semantics for them.
    *
    * @param typeName the fully qualified type name ({@code WrappedMessage.WRAPPED_TYPE_NAME})
    * @param typeId   the numeric type id ({@code WrappedMessage.WRAPPED_TYPE_ID})
    * @param message  the raw (unwrapped) message bytes ({@code WrappedMessage.WRAPPED_MESSAGE}), possibly empty
    * @since 6.0.14
    */
   public record WrappedMessageParts(String typeName, Integer typeId, byte[] message) {
      public WrappedMessageParts {
         if ((typeName == null) == (typeId == null)) {
            throw new IllegalArgumentException("Exactly one of typeName and typeId must be non-null");
         }
         Objects.requireNonNull(message, "message cannot be null");
         message = message.clone();
      }

      @Override
      public byte[] message() {
         return message.clone();
      }

      @Override
      public boolean equals(Object o) {
         if (this == o) return true;
         if (!(o instanceof WrappedMessageParts other)) return false;
         return Objects.equals(typeName, other.typeName)
               && Objects.equals(typeId, other.typeId)
               && Arrays.equals(message, other.message);
      }

      @Override
      public int hashCode() {
         int result = Objects.hash(typeName, typeId);
         result = 31 * result + Arrays.hashCode(message);
         return result;
      }

      @Override
      public String toString() {
         return "WrappedMessageParts{typeName=" + typeName
               + ", typeId=" + typeId
               + ", message=" + Arrays.toString(message) + '}';
      }
   }

   /**
    * Splits an envelope that wraps a message into its parts, without decoding the inner message.
    *
    * @param wrapped the wrapped message bytes
    * @return the type discriminator and the inner message bytes
    * @throws IllegalArgumentException if the envelope does not wrap a message (it wraps a scalar, an
    *                                  enum, a null or a container, or it is empty)
    * @throws IOException if the wrapped bytes are malformed
    * @since 6.0.14
    */
   public static WrappedMessageParts splitWrappedMessage(byte[] wrapped) throws IOException {
      return trySplitWrappedMessage(wrapped).orElseThrow(
            () -> new IllegalArgumentException("The wrapped value is not a message"));
   }

   /**
    * Splits an envelope that wraps a message into its parts, without decoding the inner message.
    * <p>
    * Only the {@code wrappedMessage} branch of the {@code scalarOrMessage} oneof is supported: an
    * envelope that wraps a scalar, an enum, a null or a container yields an empty result, so a caller
    * can decide to leave such a value untouched. Containers are recognised first because the writer
    * places the container fields and one wrapped entry per element in the same envelope, and a
    * message-typed element reuses the {@code wrappedMessage} field.
    * <p>
    * Envelope fields this version does not recognize are ignored rather than retained: joining the
    * parts produces a new envelope containing only the type discriminator and the message.
    *
    * @param wrapped the wrapped message bytes
    * @return the type discriminator and the inner message bytes, or empty if the envelope does not
    *         wrap a message
    * @throws IOException if the wrapped bytes are malformed
    * @since 6.0.14
    */
   public static Optional<WrappedMessageParts> trySplitWrappedMessage(byte[] wrapped) throws IOException {
      Objects.requireNonNull(wrapped, "wrapped cannot be null");
      String typeName = null;
      Integer typeId = null;
      byte[] message = null;
      boolean hasOtherValue = false;
      boolean hasContainer = false;
      int pos = 0;
      int end = wrapped.length;
      while (pos < end) {
         long tag = readEnvelopeVarint(wrapped, pos, end);
         pos += envelopeVarintSize(wrapped, pos);
         checkEnvelopeTag(tag);
         int fieldNumber = (int) (tag >>> 3);
         int wireType = (int) (tag & 7);
         switch (wireType) {
            case 0 -> {
               long value = readEnvelopeVarint(wrapped, pos, end);
               pos += envelopeVarintSize(wrapped, pos);
               if (fieldNumber == WrappedMessage.WRAPPED_TYPE_ID) {
                  // oneof last-field-wins: the discriminator reported is whichever came last
                  typeId = toTypeId(value);
                  typeName = null;
               } else if (isContainerField(fieldNumber)) {
                  hasContainer = true;
               } else {
                  hasOtherValue |= isValueField(fieldNumber);
               }
            }
            case 1 -> {
               if (end - pos < 8) {
                  throw new MalformedProtobufException("Truncated wrapped message");
               }
               pos += 8;
               if (isContainerField(fieldNumber)) {
                  hasContainer = true;
               } else {
                  hasOtherValue |= isValueField(fieldNumber);
               }
            }
            case 5 -> {
               if (end - pos < 4) {
                  throw new MalformedProtobufException("Truncated wrapped message");
               }
               pos += 4;
               if (isContainerField(fieldNumber)) {
                  hasContainer = true;
               } else {
                  hasOtherValue |= isValueField(fieldNumber);
               }
            }
            case 2 -> {
               long length = readEnvelopeVarint(wrapped, pos, end);
               pos += envelopeVarintSize(wrapped, pos);
               if (length < 0 || length > end - pos) {
                  throw new MalformedProtobufException("Truncated wrapped message");
               }
               if (fieldNumber == WrappedMessage.WRAPPED_TYPE_NAME) {
                  typeName = new String(wrapped, pos, (int) length, StandardCharsets.UTF_8);
                  typeId = null;
               } else if (fieldNumber == WrappedMessage.WRAPPED_MESSAGE) {
                  // a container element reuses this field, so its payload is not the wrapped message
                  message = hasContainer ? null : Arrays.copyOfRange(wrapped, pos, pos + (int) length);
               } else if (isContainerField(fieldNumber)) {
                  hasContainer = true;
               } else {
                  hasOtherValue |= isValueField(fieldNumber);
               }
               pos += (int) length;
            }
            case 3 -> {
               int depth = 1;
               int[] openGroups = new int[8];
               openGroups[0] = fieldNumber;
               while (depth > 0) {
                  if (pos >= end) {
                     throw new MalformedProtobufException("Unterminated group in wrapped message");
                  }
                  long gtag = readEnvelopeVarint(wrapped, pos, end);
                  pos += envelopeVarintSize(wrapped, pos);
                  checkEnvelopeTag(gtag);
                  int gfieldNumber = (int) (gtag >>> 3);
                  int wt = (int) (gtag & 7);
                  if (wt == 3) {
                     if (depth == openGroups.length) {
                        openGroups = Arrays.copyOf(openGroups, openGroups.length * 2);
                     }
                     openGroups[depth] = gfieldNumber;
                     depth++;
                  } else if (wt == 4) {
                     depth--;
                     if (gfieldNumber != openGroups[depth]) {
                        throw new MalformedProtobufException("Mismatched END_GROUP tag in wrapped message");
                     }
                  } else {
                     switch (wt) {
                        case 0 -> {
                           long v = readEnvelopeVarint(wrapped, pos, end);
                           pos += envelopeVarintSize(wrapped, pos);
                        }
                        case 1 -> {
                           if (end - pos < 8) {
                              throw new MalformedProtobufException("Truncated wrapped message");
                           }
                           pos += 8;
                        }
                        case 5 -> {
                           if (end - pos < 4) {
                              throw new MalformedProtobufException("Truncated wrapped message");
                           }
                           pos += 4;
                        }
                        case 2 -> {
                           long l = readEnvelopeVarint(wrapped, pos, end);
                           pos += envelopeVarintSize(wrapped, pos);
                           if (l < 0 || l > end - pos) {
                              throw new MalformedProtobufException("Truncated wrapped message");
                           }
                           pos += (int) l;
                        }
                        default -> throw new MalformedProtobufException("Invalid wire type in wrapped message");
                     }
                  }
               }
               if (isContainerField(fieldNumber)) {
                  hasContainer = true;
               } else {
                  hasOtherValue |= isValueField(fieldNumber);
               }
            }
            default -> throw new MalformedProtobufException("Invalid wire type in wrapped message");
         }
      }
      if (hasContainer) {
         // a container (array, collection, map) is not a wrapped message: the writer puts the
         // container fields and one wrapped entry per element in the same envelope, and the per-element
         // entries reuse the wrappedMessage field, so the container must be reported before the
         // message/scalar ambiguity check
         return Optional.empty();
      }
      if (message == null) {
         return Optional.empty();
      }
      if (hasOtherValue) {
         throw new MalformedProtobufException(
               "Invalid WrappedMessage encoding: the value is both a message and a scalar, enum or container");
      }
      if (typeName == null && typeId == null) {
         throw new MalformedProtobufException(
               "Invalid WrappedMessage encoding: a wrapped message requires a type name or type id");
      }
      return Optional.of(new WrappedMessageParts(typeName, typeId, message));
   }

   /**
    * A member of the {@code scalarOrMessage} oneof other than {@code wrappedMessage}: none of these
    * can accompany a wrapped message. Container fields are excluded; see {@link #isContainerField}.
    */
   private static boolean isValueField(int fieldNumber) {
      return switch (fieldNumber) {
         case WrappedMessage.WRAPPED_DOUBLE,
              WrappedMessage.WRAPPED_FLOAT,
              WrappedMessage.WRAPPED_INT64,
              WrappedMessage.WRAPPED_UINT64,
              WrappedMessage.WRAPPED_INT32,
              WrappedMessage.WRAPPED_FIXED64,
              WrappedMessage.WRAPPED_FIXED32,
              WrappedMessage.WRAPPED_BOOL,
              WrappedMessage.WRAPPED_STRING,
              WrappedMessage.WRAPPED_BYTES,
              WrappedMessage.WRAPPED_UINT32,
              WrappedMessage.WRAPPED_SFIXED32,
              WrappedMessage.WRAPPED_SFIXED64,
              WrappedMessage.WRAPPED_SINT32,
              WrappedMessage.WRAPPED_SINT64,
              WrappedMessage.WRAPPED_ENUM,
              WrappedMessage.WRAPPED_CHAR,
              WrappedMessage.WRAPPED_SHORT,
              WrappedMessage.WRAPPED_BYTE,
              WrappedMessage.WRAPPED_DATE_MILLIS,
              WrappedMessage.WRAPPED_INSTANT_SECONDS,
              WrappedMessage.WRAPPED_INSTANT_NANOS,
              WrappedMessage.WRAPPED_EMPTY -> true;
         default -> false;
      };
   }

   /**
    * A field of a container envelope (array, collection, map). A container is not a wrapped message,
    * but its elements are written into the same envelope and reuse the {@code wrappedMessage} field.
    */
   private static boolean isContainerField(int fieldNumber) {
      return switch (fieldNumber) {
         case WrappedMessage.WRAPPED_CONTAINER_SIZE,
              WrappedMessage.WRAPPED_CONTAINER_TYPE_NAME,
              WrappedMessage.WRAPPED_CONTAINER_TYPE_ID,
              WrappedMessage.WRAPPED_CONTAINER_MESSAGE -> true;
         default -> false;
      };
   }

   /**
    * A {@code wrappedTypeId} is a {@code uint32}; a wider value cannot be represented by the API.
    */
   private static int toTypeId(long value) throws IOException {
      if (value < 0 || value > 0xFFFFFFFFL) {
         throw new MalformedProtobufException("Invalid wrapped message type id: " + value);
      }
      return (int) value;
   }

   /**
    * Joins the parts of a wrapped message into an envelope, mirroring the {@link WrappedMessage}
    * envelope layout. Exactly one of {@code typeName} and {@code typeId} is required, because a
    * wrapped message is not self-describing; supplying both or neither is rejected.
    *
    * @param typeName the fully qualified type name, or {@code null}
    * @param typeId   the numeric type id, or {@code null}
    * @param message  the raw (unwrapped) message bytes, possibly empty
    * @return the wrapped message bytes
    * @throws IllegalArgumentException if both or neither of {@code typeName} and {@code typeId} are supplied
    * @throws NullPointerException     if {@code message} is {@code null}
    * @throws IOException if the join fails
    * @since 6.0.14
    */
   public static byte[] joinWrappedMessage(String typeName, Integer typeId, byte[] message) throws IOException {
      Objects.requireNonNull(message, "message cannot be null");
      if ((typeName == null) == (typeId == null)) {
         throw new IllegalArgumentException("Exactly one of typeName and typeId must be non-null");
      }
      RandomAccessOutputStream baos = RandomAccessOutputStream.withCapacity(message.length + 20);
      TagWriter writer = TagWriter.newInstance(null, baos);
      if (typeId != null) {
         writer.writeUInt32(WrappedMessage.WRAPPED_TYPE_ID, typeId);
      } else {
         writer.writeString(WrappedMessage.WRAPPED_TYPE_NAME, typeName);
      }
      writer.writeBytes(WrappedMessage.WRAPPED_MESSAGE, message);
      writer.flush();
      return baos.toByteArray();
   }

   private static long readEnvelopeVarint(byte[] buf, int pos, int end) throws IOException {
      long value = 0;
      for (int i = 0; i < 64; i += 7) {
         if (pos >= end) {
            throw new MalformedProtobufException("Truncated wrapped message");
         }
         byte b = buf[pos++];
         if (i == 63 && (b & 0x7E) != 0) {
            // the tenth byte carries only the most significant bit; any higher payload bit would be
            // shifted out beyond 64 bits and silently wrap the value
            throw new MalformedProtobufException("Malformed varint in wrapped message");
         }
         value |= (long) (b & 0x7F) << i;
         if (b >= 0) {
            return value;
         }
      }
      throw new MalformedProtobufException("Malformed varint in wrapped message");
   }

   /**
    * Validates the width and the field number of an envelope tag. A tag is an unsigned 32-bit value;
    * a wider varint must not be truncated into an int, because it would masquerade as a low, valid
    * field number.
    */
   private static void checkEnvelopeTag(long tag) throws IOException {
      if (tag < 0 || tag > 0xFFFFFFFFL) {
         throw new MalformedProtobufException("Found a protobuf tag (" + tag + ") greater than the largest allowed value");
      }
      int fieldNumber = (int) (tag >>> 3);
      if (fieldNumber < 1 || fieldNumber > MAX_FIELD_NUMBER) {
         throw new MalformedProtobufException("Invalid field number in wrapped message: " + fieldNumber);
      }
   }

   /**
    * Returns the encoded size of the varint located at the given position (recoverable from its
    * continuation bits).
    */
   private static int envelopeVarintSize(byte[] buf, int pos) {
      int size = 0;
      while ((buf[pos + size] & 0x80) != 0) {
         size++;
      }
      return size + 1;
   }

   /**
    * @deprecated since 5.0.10 Please use {@link #toWrappedStream(ImmutableSerializationContext, OutputStream, Object)} with a {@link java.io.BufferedOutputStream} instead
    */
   @Deprecated
   public static void toWrappedStream(ImmutableSerializationContext ctx, OutputStream out, Object t, int bufferSize) throws IOException {
      WrappedMessage.write(ctx, TagWriterImpl.newInstance(ctx, out, bufferSize), t);
   }

   /**
    * Converts a Protobuf encoded message to its <a href="https://developers.google.com/protocol-buffers/docs/proto3#json">
    * canonical JSON representation</a>.
    *
    * @param ctx   the serialization context
    * @param bytes the Protobuf encoded message bytes to parse
    * @return the JSON string representation
    * @throws IOException if I/O operations fail
    */
   public static String toCanonicalJSON(ImmutableSerializationContext ctx, byte[] bytes) throws IOException {
      return toCanonicalJSON(ctx, bytes, false);
   }

   /**
    * Converts a Protobuf encoded message to its <a href="https://developers.google.com/protocol-buffers/docs/proto3#json">
    * canonical JSON representation</a>.
    *
    * @param ctx         the serialization context
    * @param bytes       the Protobuf encoded message bytes to parse
    * @param prettyPrint indicates if the JSON output should use a 'pretty' human-readable format or a compact format
    * @return the JSON string representation
    * @throws IOException if I/O operations fail
    */
   public static String toCanonicalJSON(ImmutableSerializationContext ctx, byte[] bytes, boolean prettyPrint) throws IOException {
      return JsonUtils.toCanonicalJSON(ctx, bytes, prettyPrint);
   }

   public static byte[] fromCanonicalJSON(ImmutableSerializationContext ctx, Reader reader) throws IOException {
      return JsonUtils.fromCanonicalJSON(ctx, reader);
   }
}
