package org.infinispan.protostream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;

import org.infinispan.protostream.descriptors.Descriptor;
import org.infinispan.protostream.descriptors.FieldDescriptor;
import org.infinispan.protostream.domain.Account;
import org.infinispan.protostream.domain.Address;
import org.infinispan.protostream.domain.User;
import org.infinispan.protostream.test.AbstractProtoStreamTest;
import org.junit.jupiter.api.Test;

public class ProtobufFieldUpdaterTest extends AbstractProtoStreamTest {

   @Test
   public void testUpdateStringField() throws Exception {
      SerializationContext ctx = createContext();
      User user = createTestUser();
      byte[] bytes = toMessageBytes(ctx, user);

      Descriptor descriptor = ctx.getMessageDescriptor("sample_bank_account.User");
      byte[] updated = ProtobufFieldUpdater.update(descriptor, bytes, List.of(
            new ProtobufFieldUpdater.UpdateOperation(
                  ProtobufFieldUpdater.OperationType.SET,
                  new String[]{"name"},
                  List.of("UpdatedName"))
      ));

      User result = fromMessageBytes(ctx, updated, User.class);
      assertEquals("UpdatedName", result.getName());
      assertEquals("Batman", result.getSurname());
      assertEquals(1, result.getId());
   }

   @Test
   public void testUpdateIntField() throws Exception {
      SerializationContext ctx = createContext();
      User user = createTestUser();
      byte[] bytes = toMessageBytes(ctx, user);

      Descriptor descriptor = ctx.getMessageDescriptor("sample_bank_account.User");
      byte[] updated = ProtobufFieldUpdater.update(descriptor, bytes, List.of(
            new ProtobufFieldUpdater.UpdateOperation(
                  ProtobufFieldUpdater.OperationType.SET,
                  new String[]{"id"},
                  List.of(999))
      ));

      User result = fromMessageBytes(ctx, updated, User.class);
      assertEquals(999, result.getId());
      assertEquals("John", result.getName());
   }

   @Test
   public void testUpdateMultipleFields() throws Exception {
      SerializationContext ctx = createContext();
      User user = createTestUser();
      byte[] bytes = toMessageBytes(ctx, user);

      Descriptor descriptor = ctx.getMessageDescriptor("sample_bank_account.User");
      byte[] updated = ProtobufFieldUpdater.update(descriptor, bytes, List.of(
            new ProtobufFieldUpdater.UpdateOperation(
                  ProtobufFieldUpdater.OperationType.SET,
                  new String[]{"name"},
                  List.of("NewName")),
            new ProtobufFieldUpdater.UpdateOperation(
                  ProtobufFieldUpdater.OperationType.SET,
                  new String[]{"surname"},
                  List.of("NewSurname"))
      ));

      User result = fromMessageBytes(ctx, updated, User.class);
      assertEquals("NewName", result.getName());
      assertEquals("NewSurname", result.getSurname());
   }

   @Test
   public void testSetFieldToNull() throws Exception {
      SerializationContext ctx = createContext();
      User user = createTestUser();
      user.setSalutation("Mr.");
      byte[] bytes = toMessageBytes(ctx, user);

      Descriptor descriptor = ctx.getMessageDescriptor("sample_bank_account.User");
      List<Object> nullList = new java.util.ArrayList<>();
      nullList.add(null);
      byte[] updated = ProtobufFieldUpdater.update(descriptor, bytes, List.of(
            new ProtobufFieldUpdater.UpdateOperation(
                  ProtobufFieldUpdater.OperationType.SET,
                  new String[]{"salutation"},
                  nullList)
      ));

      User result = fromMessageBytes(ctx, updated, User.class);
      assertNull(result.getSalutation());
      assertEquals("John", result.getName());
   }

   @Test
   public void testAddToRepeatedField() throws Exception {
      SerializationContext ctx = createContext();
      User user = createTestUser();
      user.setAccountIds(new HashSet<>(Arrays.asList(1, 3)));
      byte[] bytes = toMessageBytes(ctx, user);

      Descriptor descriptor = ctx.getMessageDescriptor("sample_bank_account.User");
      byte[] updated = ProtobufFieldUpdater.update(descriptor, bytes, List.of(
            new ProtobufFieldUpdater.UpdateOperation(
                  ProtobufFieldUpdater.OperationType.ADD,
                  new String[]{"accountIds"},
                  List.of(42))
      ));

      User result = fromMessageBytes(ctx, updated, User.class);
      assertTrue(result.getAccountIds().contains(1));
      assertTrue(result.getAccountIds().contains(3));
      assertTrue(result.getAccountIds().contains(42));
      assertEquals(3, result.getAccountIds().size());
   }

   @Test
   public void testRemoveFromRepeatedField() throws Exception {
      SerializationContext ctx = createContext();
      User user = createTestUser();
      user.setAccountIds(new HashSet<>(Arrays.asList(1, 3, 5)));
      byte[] bytes = toMessageBytes(ctx, user);

      Descriptor descriptor = ctx.getMessageDescriptor("sample_bank_account.User");
      byte[] updated = ProtobufFieldUpdater.update(descriptor, bytes, List.of(
            new ProtobufFieldUpdater.UpdateOperation(
                  ProtobufFieldUpdater.OperationType.REMOVE,
                  new String[]{"accountIds"},
                  List.of(3))
      ));

      User result = fromMessageBytes(ctx, updated, User.class);
      assertTrue(result.getAccountIds().contains(1));
      assertTrue(result.getAccountIds().contains(5));
      assertEquals(2, result.getAccountIds().size());
   }

   @Test
   public void testPreservesUnmodifiedFields() throws Exception {
      SerializationContext ctx = createContext();
      User user = createTestUser();
      user.setAddresses(List.of(new Address("Old Street", "XYZ42", -12)));
      byte[] bytes = toMessageBytes(ctx, user);

      Descriptor descriptor = ctx.getMessageDescriptor("sample_bank_account.User");
      byte[] updated = ProtobufFieldUpdater.update(descriptor, bytes, List.of(
            new ProtobufFieldUpdater.UpdateOperation(
                  ProtobufFieldUpdater.OperationType.SET,
                  new String[]{"name"},
                  List.of("Changed"))
      ));

      User result = fromMessageBytes(ctx, updated, User.class);
      assertEquals("Changed", result.getName());
      assertEquals(1, result.getId());
      assertEquals("Batman", result.getSurname());
      assertEquals(1, result.getAddresses().size());
      assertEquals("Old Street", result.getAddresses().get(0).getStreet());
   }

   @Test
   public void testUnknownFieldsPreserved() throws Exception {
      SerializationContext ctx = createContext();
      User user = createTestUser();
      byte[] bytes = toMessageBytes(ctx, user);

      // append an unknown field (90, varint = 5) to the inner message
      byte[] unknownField = new byte[]{(byte) 0xF0, 0x05, 0x05};
      byte[] withUnknown = Arrays.copyOf(bytes, bytes.length + unknownField.length);
      System.arraycopy(unknownField, 0, withUnknown, bytes.length, unknownField.length);

      Descriptor descriptor = ctx.getMessageDescriptor("sample_bank_account.User");
      byte[] updated = ProtobufFieldUpdater.update(descriptor, withUnknown, List.of(
            new ProtobufFieldUpdater.UpdateOperation(
                  ProtobufFieldUpdater.OperationType.SET,
                  new String[]{"name"},
                  List.of("Jane"))
      ));

      // the unknown field must survive verbatim (here it was at the end of the message)
      assertArrayEquals(unknownField, Arrays.copyOfRange(updated, updated.length - unknownField.length, updated.length));
      User result = fromMessageBytes(ctx, updated, User.class);
      assertEquals("Jane", result.getName());
      assertEquals(1, result.getId());
   }

   @Test
   public void testAddRemoveRepeatedMessageField() throws Exception {
      SerializationContext ctx = createContext();
      User user = createTestUser();
      user.setAddresses(List.of(new Address("Old Street", "XYZ42", -12), new Address("Bond Street", "W23", 2)));
      byte[] bytes = toMessageBytes(ctx, user);

      Descriptor descriptor = ctx.getMessageDescriptor("sample_bank_account.User");
      byte[] updated = ProtobufFieldUpdater.update(ctx, descriptor, bytes, List.of(
            new ProtobufFieldUpdater.UpdateOperation(
                  ProtobufFieldUpdater.OperationType.ADD,
                  new String[]{"addresses"},
                  List.of(new Address("New Street", "ABC1", 3))),
            new ProtobufFieldUpdater.UpdateOperation(
                  ProtobufFieldUpdater.OperationType.REMOVE,
                  new String[]{"addresses"},
                  List.of(new Address("Old Street", "XYZ42", -12)))
      ));

      User result = fromMessageBytes(ctx, updated, User.class);
      assertEquals(2, result.getAddresses().size());
      assertEquals("Bond Street", result.getAddresses().get(0).getStreet());
      assertEquals("New Street", result.getAddresses().get(1).getStreet());
   }

   @Test
   public void testNoOpRemoveOnAbsentChainLeavesMessageUnchanged() throws Exception {
      SerializationContext ctx = createContext();
      Account account = new Account(); // no limits
      account.setDescription("Checking");
      byte[] bytes = toMessageBytes(ctx, account);

      Descriptor descriptor = ctx.getMessageDescriptor("sample_bank_account.Account");
      byte[] updated = ProtobufFieldUpdater.update(ctx, descriptor, bytes, List.of(
            new ProtobufFieldUpdater.UpdateOperation(
                  ProtobufFieldUpdater.OperationType.REMOVE,
                  new String[]{"limits", "maxDailyLimit"},
                  List.of(1.0))
      ));

      // a no-op REMOVE must not create an empty nested message
      assertArrayEquals(bytes, updated);
      Account result = fromMessageBytes(ctx, updated, Account.class);
      assertNull(result.getLimits());
   }

   @Test
   public void testAddThenNestedSetEditsThePendingMessage() throws Exception {
      SerializationContext ctx = createContext();
      User user = createTestUser(); // no addresses
      byte[] bytes = toMessageBytes(ctx, user);

      Descriptor descriptor = ctx.getMessageDescriptor("sample_bank_account.User");
      byte[] updated = ProtobufFieldUpdater.update(ctx, descriptor, bytes, List.of(
            new ProtobufFieldUpdater.UpdateOperation(
                  ProtobufFieldUpdater.OperationType.ADD,
                  new String[]{"addresses"},
                  List.of(new Address("Added", "ADD", 1))),
            new ProtobufFieldUpdater.UpdateOperation(
                  ProtobufFieldUpdater.OperationType.SET,
                  new String[]{"addresses", "street"},
                  List.of("Renamed"))
      ));

      // the dotted SET must update the pending added occurrence instead of appending a partial duplicate
      User result = fromMessageBytes(ctx, updated, User.class);
      assertEquals(1, result.getAddresses().size());
      assertEquals("Renamed", result.getAddresses().get(0).getStreet());
      assertEquals("ADD", result.getAddresses().get(0).getPostCode());
      assertEquals(1, result.getAddresses().get(0).getNumber());
   }

   @Test
   public void testDottedSetAfterReplacementRemoved() throws Exception {
      SerializationContext ctx = createContext();
      User user = createTestUser();
      user.setAddresses(List.of(new Address("Original Street", "ORIG", 1)));
      byte[] bytes = toMessageBytes(ctx, user);

      Descriptor descriptor = ctx.getMessageDescriptor("sample_bank_account.User");
      FieldDescriptor addresses = descriptor.findFieldByName("addresses");
      // replace the field, remove the replacement, then a dotted SET: the replaced-away
      // original occurrence must not come back
      byte[] updated = ProtobufFieldUpdater.update(ctx, descriptor, bytes, List.of(
            new ProtobufFieldUpdater.UpdateOperation(
                  ProtobufFieldUpdater.OperationType.SET,
                  new String[]{"addresses"},
                  List.of(new Address("Replacement", "REPL", 2))),
            new ProtobufFieldUpdater.UpdateOperation(
                  ProtobufFieldUpdater.OperationType.REMOVE,
                  new String[]{"addresses"},
                  List.of(new Address("Replacement", "REPL", 2))),
            new ProtobufFieldUpdater.UpdateOperation(
                  ProtobufFieldUpdater.OperationType.SET,
                  new String[]{"addresses", "postCode"},
                  List.of("P"))
      ));

      // the recreated message contains only the edited field (it is partial, so it is
      // verified through an editor rather than a POJO read-back)
      ProtobufMessageEditor reread = ProtobufMessageEditor.of(ctx, descriptor, updated);
      assertEquals(1, reread.getCount(addresses));
      assertNull(reread.readPath(new String[]{"addresses", "street"}));
      assertNull(reread.readPath(new String[]{"addresses", "number"}));
      assertEquals("P", reread.readPath(new String[]{"addresses", "postCode"}));
   }

   @Test
   public void testSetThenRemoveOnAbsentDottedPathIsReverted() throws Exception {
      SerializationContext ctx = createContext();
      User user = createTestUser(); // no addresses
      byte[] bytes = toMessageBytes(ctx, user);

      Descriptor descriptor = ctx.getMessageDescriptor("sample_bank_account.User");
      byte[] updated = ProtobufFieldUpdater.update(ctx, descriptor, bytes, List.of(
            op(ProtobufFieldUpdater.OperationType.SET, "addresses.street", "X"),
            op(ProtobufFieldUpdater.OperationType.REMOVE, "addresses.street", "X")));

      // the later operation wins: the chain created by the SET must not survive with the removed value
      assertArrayEquals(bytes, updated);
      User result = fromMessageBytes(ctx, updated, User.class);
      assertTrue(result.getAddresses() == null || result.getAddresses().isEmpty());
   }

   @Test
   public void testSetThenRemoveOnExistingDottedPathIsReverted() throws Exception {
      SerializationContext ctx = ProtobufUtil.newSerializationContext();
      ctx.registerProtoFiles(FileDescriptorSource.fromString("revert.proto", """
            syntax = "proto2";
            package revert;
            message Outer {
               optional Inner inner = 1;
            }
            message Inner {
               optional int32 kept = 1;
               optional int32 edited = 2;
            }
            """));
      Descriptor descriptor = ctx.getMessageDescriptor("revert.Outer");
      // Outer { inner { kept: 1 } }
      byte[] bytes = new byte[]{0x0A, 0x02, 0x08, 0x01};

      byte[] updated = ProtobufFieldUpdater.update(ctx, descriptor, bytes, List.of(
            op(ProtobufFieldUpdater.OperationType.SET, "inner.edited", 2),
            op(ProtobufFieldUpdater.OperationType.REMOVE, "inner.edited", 2)));

      // the nested occurrence must be refreshed, not left holding the earlier value
      assertArrayEquals(bytes, updated);
      ProtobufMessageEditor reread = ProtobufMessageEditor.of(descriptor, updated);
      assertEquals(1, reread.readPath(new String[]{"inner", "kept"}));
      assertNull(reread.readPath(new String[]{"inner", "edited"}));
   }

   @Test
   public void testAddDuplicatesThenRemoveRemovesAll() throws Exception {
      SerializationContext ctx = createContext();
      User user = createTestUser();
      user.setAccountIds(new HashSet<>(Arrays.asList(1, 3)));
      byte[] bytes = toMessageBytes(ctx, user);

      Descriptor descriptor = ctx.getMessageDescriptor("sample_bank_account.User");
      byte[] updated = ProtobufFieldUpdater.update(ctx, descriptor, bytes, List.of(
            op(ProtobufFieldUpdater.OperationType.ADD, "accountIds", 7),
            op(ProtobufFieldUpdater.OperationType.ADD, "accountIds", 7),
            op(ProtobufFieldUpdater.OperationType.REMOVE, "accountIds", 7)));

      User result = fromMessageBytes(ctx, updated, User.class);
      assertEquals(new HashSet<>(Arrays.asList(1, 3)), result.getAccountIds());
   }

   private static ProtobufFieldUpdater.UpdateOperation op(ProtobufFieldUpdater.OperationType type, String path,
                                                           Object... values) {
      return new ProtobufFieldUpdater.UpdateOperation(type, path.split("\\."), List.of(values));
   }

   private User createTestUser() {
      User user = new User();
      user.setId(1);
      user.setName("John");
      user.setSurname("Batman");
      user.setGender(User.Gender.MALE);
      return user;
   }

   private byte[] toMessageBytes(SerializationContext ctx, Object obj) throws IOException {
      byte[] wrapped = ProtobufUtil.toWrappedByteArray(ctx, obj);
      return extractInnerMessageBytes(ctx, wrapped);
   }

   private <T> T fromMessageBytes(SerializationContext ctx, byte[] messageBytes, Class<T> clazz) throws IOException {
      byte[] wrapped = wrapMessageBytes(ctx, messageBytes, clazz);
      return ProtobufUtil.fromWrappedByteArray(ctx, wrapped);
   }

   private byte[] extractInnerMessageBytes(ImmutableSerializationContext ctx, byte[] wrappedBytes) throws IOException {
      var reader = org.infinispan.protostream.impl.TagReaderImpl.newInstance(ctx, wrappedBytes);
      byte[] innerBytes = null;
      int tag;
      while ((tag = reader.readTag()) != 0) {
         int fieldNumber = org.infinispan.protostream.descriptors.WireType.getTagFieldNumber(tag);
         if (fieldNumber == WrappedMessage.WRAPPED_MESSAGE) {
            innerBytes = reader.readByteArray();
         } else {
            reader.skipField(tag);
         }
      }
      if (innerBytes == null) {
         throw new IOException("No wrapped message found");
      }
      return innerBytes;
   }

   private <T> byte[] wrapMessageBytes(ImmutableSerializationContext ctx, byte[] innerBytes, Class<T> clazz) throws IOException {
      String typeName = ctx.getMarshaller(clazz).getTypeName();
      Integer typeId = ctx.getDescriptorByName(typeName).getTypeId();

      var baos = new org.infinispan.protostream.impl.RandomAccessOutputStreamImpl(innerBytes.length + 20);
      var writer = org.infinispan.protostream.impl.TagWriterImpl.newInstance(ctx, (RandomAccessOutputStream) baos);

      if (typeId != null && typeId >= 0) {
         writer.writeUInt32(WrappedMessage.WRAPPED_TYPE_ID, typeId);
      } else {
         writer.writeString(WrappedMessage.WRAPPED_TYPE_NAME, typeName);
      }
      writer.writeBytes(WrappedMessage.WRAPPED_MESSAGE, innerBytes);
      writer.flush();
      return baos.toByteArray();
   }
}
