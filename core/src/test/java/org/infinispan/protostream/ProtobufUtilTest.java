package org.infinispan.protostream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.infinispan.protostream.domain.Account.Currency.BRL;
import static org.infinispan.protostream.domain.Account.Currency.USD;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.function.Function;

import org.infinispan.protostream.domain.Account;
import org.infinispan.protostream.domain.Address;
import org.infinispan.protostream.domain.Item;
import org.infinispan.protostream.domain.Numerics;
import org.infinispan.protostream.domain.User;
import org.infinispan.protostream.descriptors.WireType;
import org.infinispan.protostream.impl.TagWriterImpl;
import org.infinispan.protostream.test.AbstractProtoStreamTest;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;

/**
 * @author anistor@redhat.com
 */
public class ProtobufUtilTest extends AbstractProtoStreamTest {

   @Test
   public void testComputeMessageSize() throws Exception {
      ImmutableSerializationContext ctx = createContext();

      User user = new User();
      user.setId(1);
      user.setName("John");
      user.setSurname("Batman");
      user.setGender(User.Gender.MALE);
      user.setAccountIds(new HashSet<>(Arrays.asList(1, 3)));
      user.setAddresses(Arrays.asList(new Address("Old Street", "XYZ42", -12), new Address("Bond Street", "W23", 2)));

      int expectedMessageSize = ProtobufUtil.toByteArray(ctx, user).length;

      int messageSize = ProtobufUtil.computeMessageSize(ctx, user);
      int estimateSize = ProtobufUtil.estimateMessageSize(ctx, user);

      assertTrue(estimateSize >= messageSize, "Estimate was: " + estimateSize + " and actual is: " + messageSize);

      assertEquals(expectedMessageSize, messageSize);

      expectedMessageSize = ProtobufUtil.toWrappedByteArray(ctx, user).length;

      messageSize = ProtobufUtil.computeWrappedMessageSize(ctx, user);
      estimateSize = ProtobufUtil.estimateMessageSize(ctx, user);

      assertTrue(estimateSize >= messageSize, "Estimate was: " + estimateSize + " and actual is: " + messageSize);

      assertEquals(expectedMessageSize, messageSize);
   }

   @Test
   public void testFromByteArrayWithExtraPadding() throws Exception {
      ImmutableSerializationContext ctx = createContext();

      User user = new User();
      user.setId(1);
      user.setName("John");
      user.setSurname("Batman");
      user.setGender(User.Gender.MALE);
      user.setAccountIds(new HashSet<>(Arrays.asList(1, 3)));
      user.setAddresses(Arrays.asList(new Address("Old Street", "XYZ42", -12), new Address("Bond Street", "W23", 2)));

      byte[] userBytes = ProtobufUtil.toByteArray(ctx, user);
      byte[] userBytesWithPadding = new byte[userBytes.length + 20];
      System.arraycopy(userBytes, 0, userBytesWithPadding, 0, userBytes.length);
      Arrays.fill(userBytesWithPadding, userBytes.length, userBytes.length + 20, (byte) 42);

      assertThrows(MalformedProtobufException.class, () ->
            ProtobufUtil.fromByteArray(ctx, userBytesWithPadding, User.class));
   }

   @Test
   public void testFromWrappedByteArrayWithExtraPadding() throws Exception {
      ImmutableSerializationContext ctx = createContext();

      User user = new User();
      user.setId(1);
      user.setName("John");
      user.setSurname("Batman");
      user.setGender(User.Gender.MALE);
      user.setAccountIds(new HashSet<>(Arrays.asList(1, 3)));
      user.setAddresses(Arrays.asList(new Address("Old Street", "XYZ42", -12), new Address("Bond Street", "W23", 2)));

      byte[] userBytes = ProtobufUtil.toWrappedByteArray(ctx, user);
      byte[] userBytesWithPadding = new byte[userBytes.length + 20];
      System.arraycopy(userBytes, 0, userBytesWithPadding, 0, userBytes.length);
      Arrays.fill(userBytesWithPadding, userBytes.length, userBytes.length + 20, (byte) 42);

      assertThrows(IllegalStateException.class, () ->
            ProtobufUtil.fromWrappedByteArray(ctx, userBytesWithPadding));
   }

   @Test
   public void testFromWrappedByteArrayMessageTypeWithoutMessage() throws Exception {
      ImmutableSerializationContext ctx = createContext();

      // wrappedTypeId twice, the last one being 0 (WrappedMessage itself), and no wrappedMessage
      byte[] repeatedTypeId = {(byte) 0x98, 0x01, 0x28, (byte) 0x98, 0x01, 0x00};
      assertThat(assertThrows(IOException.class, () -> ProtobufUtil.fromWrappedByteArray(ctx, repeatedTypeId)))
            .hasMessageContaining("Invalid WrappedMessage encoding");

      // a message type name paired with an enum value
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      TagWriter writer = TagWriterImpl.newInstance(ctx, out);
      writer.writeString(WrappedMessage.WRAPPED_TYPE_NAME, "sample_bank_account.User");
      writer.writeEnum(WrappedMessage.WRAPPED_ENUM, 1);
      writer.flush();
      assertThat(assertThrows(IOException.class, () -> ProtobufUtil.fromWrappedByteArray(ctx, out.toByteArray())))
            .hasMessageContaining("Invalid WrappedMessage encoding");

      // a real enum still works
      byte[] wrappedEnum = ProtobufUtil.toWrappedByteArray(ctx, BRL);
      assertEquals(BRL, ProtobufUtil.<Account.Currency>fromWrappedByteArray(ctx, wrappedEnum));
   }

   @Test
   public void testFromWrappedByteArrayEnumTypeWithMessage() throws Exception {
      ImmutableSerializationContext ctx = createContext();

      // the type can come before or after the message bytes, and the two orders are read differently
      for (boolean typeFirst : new boolean[]{true, false}) {
         ByteArrayOutputStream out = new ByteArrayOutputStream();
         TagWriter writer = TagWriterImpl.newInstance(ctx, out);
         if (typeFirst) {
            writer.writeString(WrappedMessage.WRAPPED_TYPE_NAME, "sample_bank_account.Account.Currency");
         }
         writer.writeBytes(WrappedMessage.WRAPPED_MESSAGE, new byte[]{0x08, 0x01});
         if (!typeFirst) {
            writer.writeString(WrappedMessage.WRAPPED_TYPE_NAME, "sample_bank_account.Account.Currency");
         }
         writer.flush();
         assertThat(assertThrows(IOException.class, () -> ProtobufUtil.fromWrappedByteArray(ctx, out.toByteArray())))
               .hasMessageContaining("Invalid WrappedMessage encoding");
      }
   }

   @Test
   public void testMessageWrapping() throws Exception {
      ImmutableSerializationContext ctx = createContext();

      User user = new User();
      user.setId(1);
      user.setName("John");
      user.setSurname("Batman");
      user.setGender(User.Gender.MALE);
      user.setAccountIds(new HashSet<>(Arrays.asList(1, 3)));
      user.setAddresses(Arrays.asList(new Address("Old Street", "XYZ42", -12), new Address("Bond Street", "W23", 2)));

      byte[] userBytes1 = ProtobufUtil.toWrappedByteArray(ctx, user);

      byte[] userBytes2 = ProtobufUtil.toByteArray(ctx, new WrappedMessage(user));

      // assert that toWrappedByteArray works correctly as a shorthand for toByteArray on a WrappedMessage
      assertArrayEquals(userBytes1, userBytes2);
   }

   @Test
   public void testMessageWrappingStream() throws Exception {
      ImmutableSerializationContext ctx = createContext();

      User user = new User();
      user.setId(1);
      user.setName("John");
      user.setSurname("Batman");
      user.setGender(User.Gender.MALE);
      user.setAccountIds(new HashSet<>(Arrays.asList(1, 3)));
      user.setAddresses(Arrays.asList(new Address("Old Street", "XYZ42", -12), new Address("Bond Street", "W23", 2)));

      byte[] userBytes1;
      try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
         ProtobufUtil.toWrappedStream(ctx, out, user);
         userBytes1 = out.toByteArray();
      }

      try (InputStream in = new ByteArrayInputStream(userBytes1)) {
         User user1 = ProtobufUtil.fromWrappedStream(ctx, in, userBytes1.length);
         assertEquals(user, user1);
      }
   }

   @Test
   public void testWithInvalidJson() throws Exception {
      Throwable error = testFromJson("john");
      assertInstanceOf(IllegalStateException.class, error);
      assertTrue(error.getMessage().contains("Invalid JSON"));
   }

   @Test
   public void testWithInvalidMetaField() throws Exception {
      Throwable error = testFromJson("{\"_type\":\"inexistent\",\"street\":\"Abbey Rd\",\"postCode\":\"NW89AY\",\"number\":\"true\"}");
      assertNotNull(error);
   }

   @Test
   public void testWithMismatchedFieldType() throws Exception {
      Throwable error = testFromJson("{\"_type\":\"sample_bank_account.User.Address\",\"street\":\"Abbey Rd\",\"postCode\":\"NW89AY\",\"number\":\"true\"}");
      assertInstanceOf(NumberFormatException.class, error);
   }

   @Test
   public void testWithMismatchedArrayType() throws Exception {
      Throwable error = testFromJson("{\"_type\":\"sample_bank_account.User\",\"id\":[1,2,3],\"accountIds\":[12,24],\"name\":\"John\",\"surname\":\"Batman\",\"gender\":\"MALE\"}");
      assertInstanceOf(IllegalStateException.class, error);
      assertTrue(error.getMessage().contains("not an array"));
   }

   @Test
   public void testWithMismatchedMessageType() throws Exception {
      Throwable error = testFromJson("{\"_type\":\"sample_bank_account.User\",\"id\":1,\"accountIds\":[12,24],\"name\":{\"name\":\"John\"},\"surname\":\"Batman\",\"gender\":\"MALE\"}");
      assertInstanceOf(IllegalStateException.class, error);
      assertTrue(error.getMessage().contains("Field 'name' is not an object"));
   }

   @Test
   public void testWithMismatchedArrayType2() throws Exception {
      Throwable error = testFromJson("{\"_type\":\"sample_bank_account.User\",\"id\":1,\"accountIds\":[12,24],\"name\":[1,2,3],\"surname\":\"Batman\",\"gender\":\"MALE\"}");
      assertInstanceOf(IllegalStateException.class, error);
      assertTrue(error.getMessage().contains("Field 'name' is not an array"));
   }

   @Test
   public void testJsonWithDifferentFieldOrder() throws Exception {
      SerializationContext ctx = createContext();
      String json = "{\"_type\":\"sample_bank_account.Account\",\"hardLimits\":{\"maxDailyLimit\":5,\"maxTransactionLimit\":35},\"limits\":{\"maxDailyLimit\":1.5,\"maxTransactionLimit\":3.5,\"payees\":[\"Madoff\", \"Ponzi\"]},\"description\":\"test account\",\"creationDate\":\"1500508800000\",\"blurb\":[\"\",\"ew==\",\"AQIDBA==\"],\"currencies\":[\"USD\",\"BRL\"],\"id\":1}";
      byte[] bytes = ProtobufUtil.fromCanonicalJSON(ctx, new StringReader(json));

      Account account = ProtobufUtil.fromWrappedByteArray(ctx, bytes);

      assertEquals(createAccount(), account);
   }

   @Test
   public void testJsonBytesWithIntArray() throws Exception {
      SerializationContext context = createContext();
      Item.ItemSchema.INSTANCE.register(context);

      Item java = new Item("c7", new byte[]{7, 7, 7}, new float[]{1.1f, 1.1f, 1.1f}, new int[]{7, 7, 7}, "bla bla bla");
      byte[] proto = ProtobufUtil.toWrappedByteArray(context, java);
      String json = ProtobufUtil.toCanonicalJSON(context, proto);

      // Covert back JSON -> Proto -> Java
      byte[] proto2 = ProtobufUtil.fromCanonicalJSON(context, new StringReader(json));
      Item java2 = ProtobufUtil.fromWrappedByteArray(context, proto2);
      assertEquals(java, java2);

      // Moreover, we want to parse also Java byte[] / Proto bytes fields in the JSON format `[7,7,7]`
      String alternativeJson = "{\"_type\":\"Item\",\"code\":\"c7\",\"byteVector\":[7,7,7],\"floatVector\":[1.1,1.1,1.1],\"integerVector\":[7,7,7],\"buggy\":\"bla bla bla\"}";
      byte[] proto3 = ProtobufUtil.fromCanonicalJSON(context, new StringReader(alternativeJson));
      Item java3 = ProtobufUtil.fromWrappedByteArray(context, proto3);
      assertEquals(java, java3);
   }

   @Test
   public void testJsonWithNull() throws Exception {
      SerializationContext ctx = createContext();
      String json = "null";
      byte[] bytes = ProtobufUtil.fromCanonicalJSON(ctx, new StringReader(json));

      Object obj = ProtobufUtil.fromWrappedByteArray(ctx, bytes);
      assertNull(obj);
   }

   @Test
   public void testWithMalformedJson() throws Exception {
      Throwable error = testFromJson("{'_type':'sample_bank_account.User.Address','street':'Abbey Rd',}");
      assertInstanceOf(IllegalStateException.class, error);
      assertTrue(error.getMessage().contains("Invalid JSON"));
   }

   @Test
   public void testWithInvalidTopLevelObject() throws Exception {
      Throwable error = testFromJson("[{\"a\":1}]");
      assertInstanceOf(IllegalStateException.class, error);
      assertTrue(error.getMessage().contains("Invalid top level object"));
   }

   @Test
   public void testWithMissingTypeSpecialField() throws Exception {
      Throwable error = testFromJson("{ \"street\":\"Abbey Rd\" }");
      assertInstanceOf(IllegalStateException.class, error);
      assertTrue(error.getMessage().contains("Expected field '_type' but it was 'street'"));
   }

   @Test
   public void testWithMissingValueSpecialField() throws Exception {
      Throwable error = testFromJson("{ \"_type\":\"double\", \"person\": true }");
      assertInstanceOf(IllegalStateException.class, error);
      assertTrue(error.getMessage().contains("Expected field '_value' but it was 'person"));
   }

   @Test
   public void testWithInvalidField() throws Exception {
      Throwable error = testFromJson("{\"_type\":\"sample_bank_account.User.Address\",\"rua\":\"Abbey Rd\",\"postCode\":\"NW89AY\",\"number\":3}");
      assertInstanceOf(IllegalStateException.class, error);
      assertTrue(error.getMessage().contains("field 'rua' was not found"));
   }

   @Test
   public void testWithInvalidEnumField() throws Exception {
      Throwable error = testFromJson("{\"_type\":\"sample_bank_account.User\",\"id\":1,\"accountIds\":[1,3],\"name\":\"John\",\"surname\":\"Batman\",\"gender\":\"NOT SURE\"}");
      assertInstanceOf(IllegalStateException.class, error);
      assertTrue(error.getMessage().contains("Invalid enum value 'NOT SURE'"));
   }

   @Test
   public void testWithNullEnumValue() throws Exception {
      Throwable error = testFromJson("{\"_type\":\"sample_bank_account.Account.Currency\",\"_value\": null}");
      assertInstanceOf(IllegalStateException.class, error);
      assertTrue(error.getMessage().contains("Invalid enum value 'null'"));
   }

   @Test
   public void testWithWrongTypeEnumValue() throws Exception {
      Throwable error = testFromJson("{\"_type\":\"sample_bank_account.Account.Currency\",\"_value\":true}");
      assertInstanceOf(IllegalStateException.class, error);
      assertTrue(error.getMessage().contains("Invalid enum value 'true'"));
   }

   @Test
   public void testCanonicalJSON() throws Exception {
      ImmutableSerializationContext ctx = createContext();

      User user = new User();
      user.setId(1);
      user.setName("John");
      user.setSurname("Batman");
      user.setGender(User.Gender.MALE);
      user.setAccountIds(new HashSet<>(Arrays.asList(1, 3)));
      user.setAddresses(Arrays.asList(new Address("Old Street", "XYZ42", -12, false), new Address("Bond Street", "W23", 2, true)));

      Address address = new Address("Abbey Rd", "NW89AY", 3);

      Account account = createAccount();

      testJsonConversion(ctx, address);
      testJsonConversion(ctx, 3.14);
      testJsonConversion(ctx, 777L);
      testJsonConversion(ctx, 3.14f);
      testJsonConversion(ctx, 1);
      testJsonConversion(ctx, null);
      testJsonConversion(ctx, true);
      testJsonConversion(ctx, "Merry Christmas, you filthy animal. And a Happy New Year!");
      testJsonConversion(ctx, User.Gender.FEMALE);
      testJsonConversion(ctx, account);
      testJsonConversion(ctx, user);
   }

   @Test
   public void testNumericPrimitives() throws Exception {
      ImmutableSerializationContext ctx = createContext();
      Numerics numerics = new Numerics(Byte.MAX_VALUE, Short.MAX_VALUE, Integer.MAX_VALUE, Long.MAX_VALUE, Float.MAX_VALUE, Double.MAX_VALUE);

      testJsonConversion(ctx, numerics);

      testJsonConversion(ctx, 1);
      testJsonConversion(ctx, (byte) 1, false, Integer::byteValue);
      testJsonConversion(ctx, (short) 1, false, Integer::shortValue);
      testJsonConversion(ctx, (long) 1);
      testJsonConversion(ctx, (float) 1);
      testJsonConversion(ctx, (double) 1);
   }

   @Test
   public void testJsonLong() throws IOException {
      ImmutableSerializationContext ctx = createContext();

      User user = new User();
      user.setName("");
      user.setId(1);
      user.setQrCode(12345667L);

      byte[] marshalled = ProtobufUtil.toWrappedByteArray(ctx, user);
      String json = ProtobufUtil.toCanonicalJSON(ctx, marshalled, true);

      assertThat(json).contains("\"qrCode\": 12345667");
   }

   @Test
   public void testEscaping() throws Exception {
      ImmutableSerializationContext ctx = createContext();

      String unescapedString = "This is a line.\nThis is another line.\tA tab later in the same line";

      byte[] marshalled = ProtobufUtil.toWrappedByteArray(ctx, unescapedString);
      String json = ProtobufUtil.toCanonicalJSON(ctx, marshalled, false);

      assertEquals("{\"_type\":\"string\",\"_value\":\"This is a line.\\nThis is another line.\\tA tab later in the same line\"}", json);
   }

   @Test
   public void testLatin1EncodedString() throws Exception {
      ImmutableSerializationContext ctx = createContext();

      // String with Latin-1 specific characters
      String latin1String = "Grüße aus München und Zürich!";

      byte[] marshalled = ProtobufUtil.toWrappedByteArray(ctx, latin1String);
      String unmarshalledString = ProtobufUtil.fromWrappedByteArray(ctx, marshalled);

      assertEquals(latin1String, unmarshalledString);
   }

   @Test
   public void testUtf8EncodedString() throws Exception {
      ImmutableSerializationContext ctx = createContext();

      // String with UTF-8 specific characters (e.g., emojis, characters from other languages)
      String utf8String = "你好世界! This is a test with UTF-8 characters. 👋";

      byte[] marshalled = ProtobufUtil.toWrappedByteArray(ctx, utf8String);
      String unmarshalledString = ProtobufUtil.fromWrappedByteArray(ctx, marshalled);

      assertEquals(utf8String, unmarshalledString);
   }

   @Test
   public void testArrayOfEnum() throws Exception {
      Account account = createAccount();
      SerializationContext context = createContext();
      byte[] bytes = ProtobufUtil.toWrappedByteArray(context, account);

      Account acc = ProtobufUtil.fromWrappedByteArray(context, bytes);
      assertEquals(acc, account);
   }

   @Test
   public void test32BitsNumberBoundaries() throws IOException {
      ImmutableSerializationContext ctx = createContext();

      //uint32 / fixed32 are both unsigned integer
      // negative -> exception
      expectNumberFormatExceptionWithJson(ctx, "uint32", "-1");
      expectNumberFormatExceptionWithJson(ctx, "fixed32", "-1");
      // max uint32 value -> ok
      assertJsonNumber(ctx, "uint32", "4294967295");
      assertJsonNumber(ctx, "fixed32", "4294967295");
      // more than unsigned int value -> exception
      expectNumberFormatExceptionWithJson(ctx, "uint32", "4294967296");
      expectNumberFormatExceptionWithJson(ctx, "fixed32", "4294967296");

      // int32, sfixed32, sint32 are signed integers
      // less than Integer.MIN_VALUE -> exception
      expectNumberFormatExceptionWithJson(ctx, "int32", "-2147483649");
      expectNumberFormatExceptionWithJson(ctx, "sfixed32", "-2147483649");
      expectNumberFormatExceptionWithJson(ctx, "sint32", "-2147483649");
      // Integer.MIN_VALUE -> ok
      assertJsonNumber(ctx, "int32", "-2147483648");
      assertJsonNumber(ctx, "sfixed32", "-2147483648");
      assertJsonNumber(ctx, "sint32", "-2147483648");
      // Integer.MAX_VALUE -> ok
      assertJsonNumber(ctx, "int32", "2147483647");
      assertJsonNumber(ctx, "sfixed32", "2147483647");
      assertJsonNumber(ctx, "sint32", "2147483647");
      // greater than Integer.MAX_VALUE -> exception
      expectNumberFormatExceptionWithJson(ctx, "int32", "2147483648");
      expectNumberFormatExceptionWithJson(ctx, "sfixed32", "2147483648");
      expectNumberFormatExceptionWithJson(ctx, "sint32", "2147483648");
   }

   @Test
   public void test64BitsNumberBoundaries() throws IOException {
      ImmutableSerializationContext ctx = createContext();

      //uint64 / fixed64 are both unsigned longs
      // negative -> exception
      expectNumberFormatExceptionWithJson(ctx, "uint64", "-1");
      expectNumberFormatExceptionWithJson(ctx, "fixed64", "-1");
      // max uint64 value -> ok
      assertJsonNumber(ctx, "uint64", "18446744073709551615");
      assertJsonNumber(ctx, "fixed64", "18446744073709551615");
      // more than unsigned int value -> exception
      expectNumberFormatExceptionWithJson(ctx, "uint64", "18446744073709551616");
      expectNumberFormatExceptionWithJson(ctx, "fixed64", "18446744073709551616");

      // int64, sfixed64, sint64 are signed longs
      // less than Long.MIN_VALUE -> exception
      expectNumberFormatExceptionWithJson(ctx, "int64", "-9223372036854775809");
      expectNumberFormatExceptionWithJson(ctx, "sfixed64", "-9223372036854775809");
      expectNumberFormatExceptionWithJson(ctx, "sint64", "-9223372036854775809");
      // Long.MIN_VALUE -> ok
      assertJsonNumber(ctx, "int64", "-9223372036854775808");
      assertJsonNumber(ctx, "sfixed64", "-9223372036854775808");
      assertJsonNumber(ctx, "sint64", "-9223372036854775808");
      // Long.MAX_VALUE -> ok
      assertJsonNumber(ctx, "int64", "9223372036854775807");
      assertJsonNumber(ctx, "sfixed64", "9223372036854775807");
      assertJsonNumber(ctx, "sint64", "9223372036854775807");
      // greater than Long.MAX_VALUE -> exception
      expectNumberFormatExceptionWithJson(ctx, "int64", "9223372036854775808");
      expectNumberFormatExceptionWithJson(ctx, "sfixed64", "9223372036854775808");
      expectNumberFormatExceptionWithJson(ctx, "sint64", "9223372036854775808");
   }

   private static StringReader primitiveNumericJson(String type, String value) {
      return new StringReader(String.format("{\"_type\": \"%s\", \"_value\": %s}", type, value));
   }

   private static void assertJsonNumber(ImmutableSerializationContext ctx, String type, String number) throws IOException {
      byte[] bytes = ProtobufUtil.fromCanonicalJSON(ctx, primitiveNumericJson(type, number));
      String json = ProtobufUtil.toCanonicalJSON(ctx, bytes);
      assertThat(json).contains(type);
      assertThat(json).contains(number);
   }

   private static void expectNumberFormatExceptionWithJson(ImmutableSerializationContext ctx, String type, String number) {
      try {
         ProtobufUtil.fromCanonicalJSON(ctx, primitiveNumericJson(type, number));
         fail(number + " is not a valid " + type + " numeric value");
      } catch (Exception e) {
         assertInstanceOf(NumberFormatException.class, e, "Wrong exception " + e.getMessage());
      }
   }

   private Account createAccount() {
      Account account = new Account();
      account.setId(1);
      account.setDescription("test account");
      Account.Limits limits = new Account.Limits();
      limits.setMaxDailyLimit(1.5);
      limits.setMaxTransactionLimit(3.5);
      limits.setPayees(new String[]{"Madoff", "Ponzi"});
      account.setLimits(limits);
      Account.Limits hardLimits = new Account.Limits();
      hardLimits.setMaxDailyLimit(5d);
      hardLimits.setMaxTransactionLimit(35d);
      account.setHardLimits(hardLimits);
      Date creationDate = Date.from(LocalDate.of(2017, 7, 20).atStartOfDay().toInstant(ZoneOffset.UTC));
      account.setCreationDate(creationDate);
      List<byte[]> blurb = new ArrayList<>();
      blurb.add(new byte[0]);
      blurb.add(new byte[]{123});
      blurb.add(new byte[]{1, 2, 3, 4});
      account.setBlurb(blurb);
      account.setCurrencies(new Account.Currency[]{USD, BRL});
      return account;
   }

   private Throwable testFromJson(String json) throws IOException {
      ImmutableSerializationContext ctx = createContext();
      try {
         ProtobufUtil.fromCanonicalJSON(ctx, new StringReader(json));
      } catch (Throwable e) {
         return e;
      }
      return null;
   }

   private <T> void testJsonConversion(ImmutableSerializationContext ctx, T object, boolean prettyPrint) throws IOException {
      testJsonConversion(ctx, object, prettyPrint, Function.identity());
   }

   private <T, C> void testJsonConversion(ImmutableSerializationContext ctx, T object, boolean prettyPrint, Function<C, T> mapper) throws IOException {
      byte[] marshalled = ProtobufUtil.toWrappedByteArray(ctx, object);
      String json = ProtobufUtil.toCanonicalJSON(ctx, marshalled, prettyPrint);
      assertValid(json);
      byte[] bytes = ProtobufUtil.fromCanonicalJSON(ctx, new StringReader(json));

      C c = ProtobufUtil.fromWrappedByteArray(ctx, bytes);
      T t = mapper.apply(c);
      assertEquals(object, t);

      // No mapping was needed between the types.
      // For example, we can serialize a byte but that is transformed into an int. This check would fail.
      if (t == c) assertArrayEquals(marshalled, bytes);
   }

   private <T> void testJsonConversion(ImmutableSerializationContext ctx, T object) throws IOException {
      testJsonConversion(ctx, object, false);
   }

   private void assertValid(String json) {
      assertTrue(json == null || !json.isEmpty());
      try (JsonParser parser = new JsonFactory().createParser(json)) {
         while (parser.nextToken() != null) {
            // read all tokens and hope for no errors
         }
      } catch (Exception e) {
         fail("Invalid JSON found : " + json);
      }
   }

   @Test
   public void testLongNestedMessage() throws Exception {
      ImmutableSerializationContext ctx = createContext();

      User user = new User();
      user.setId(1);
      user.setName("John");
      user.setSurname("Batman");
      user.setGender(User.Gender.MALE);
      user.setAccountIds(new HashSet<>(Arrays.asList(1, 3)));
      user.setAddresses(Arrays.asList(
         new Address("Old Street", "XYZ42", -12),
         // This address will serialize to be longer than 127 requiring more than 1 byte per size
         new Address("Bond Street".repeat(12), "W23", 2),
         new Address("Long Foo".repeat(20), "Y791", 23)
      ));

      byte[] bytes = ProtobufUtil.toWrappedByteArray(ctx, user);

      User userResult = ProtobufUtil.fromWrappedByteArray(ctx, bytes);

      assertEquals(user, userResult);
   }

   @Test
   public void testSchemaWithRepeatedFields() throws Exception {
      SerializationContext ctx = ProtobufUtil.newSerializationContext();
      final String protoDefinition =
         """
            syntax = "proto2";
            message ParentEntity {
                required string value=1;
                repeated ChildEntity childs=2;
            }
            message ChildEntity {
               required string name=1;
            }
            """;
      ctx.registerProtoFiles(FileDescriptorSource.fromString("parent_child_definition.proto", protoDefinition));

      final String jsonWithNestedWithType = """
         {
            "_type": "ParentEntity",
            "value": "Rosa",
            "childs": [
               {
                  "_type": "ChildEntity",
                  "name":"Rosita"
               }
            ]
         }""";
      byte[] protobuf = ProtobufUtil.fromCanonicalJSON(ctx, new StringReader(jsonWithNestedWithType));
      String converted = ProtobufUtil.toCanonicalJSON(ctx, protobuf);
      assertValid(converted);
      assertEquals(jsonWithNestedWithType.replaceAll("[\\s\\n]+", ""), converted);

      final String jsonWithNestedWithTypeWithoutType = """
          {
            "_type": "ParentEntity",
            "value": "Rosa",
            "childs": [
               {
                  "name":"Rosita"
               }
            ]
         }""";
      protobuf = ProtobufUtil.fromCanonicalJSON(ctx, new StringReader(jsonWithNestedWithTypeWithoutType));
      converted = ProtobufUtil.toCanonicalJSON(ctx, protobuf);
      assertValid(converted);
      assertEquals(jsonWithNestedWithType.replaceAll("[\\s\\n]+", ""), converted);
   }

   @Test
   public void testSchemaWithRepeatedFields2() throws Exception {
      SerializationContext ctx = ProtobufUtil.newSerializationContext();
      final String protoDefinition = """
         syntax = "proto2";
         message Outer {
             optional string name=1;
             repeated Middle middle=2;
         }
         message Middle {
            optional string name=1;
            repeated Inner inner=2;
         }
         message Inner {
            optional string name=1;
         }""";
      ctx.registerProtoFiles(FileDescriptorSource.fromString("multilevel.proto", protoDefinition));

      final String json = """
         {
            "_type": "Outer",
            "name": "outside",
            "middle": [
               {
                  "_type": "Middle",
                  "name": "between",
                  "inner": [
                     {
                        "_type": "Inner",
                        "name": "inside"
                     }
                  ]
               }
            ]
         }""";
      byte[] protobuf = ProtobufUtil.fromCanonicalJSON(ctx, new StringReader(json));
      String converted = ProtobufUtil.toCanonicalJSON(ctx, protobuf);
      assertValid(converted);
      assertEquals(json.replaceAll("[\\s\\n]+", ""), converted);
   }

   @Test
   public void testNestedRepeatedFieldsMultipleElements() throws Exception {
      SerializationContext ctx = ProtobufUtil.newSerializationContext();
      final String protoDefinition = """
         syntax = "proto2";
         message Outer {
             optional string name=1;
             repeated Middle middle=2;
         }
         message Middle {
            optional string name=1;
            repeated Inner inner=2;
         }
         message Inner {
            optional string name=1;
         }""";
      ctx.registerProtoFiles(FileDescriptorSource.fromString("multilevel.proto", protoDefinition));

      final String json = """
         {
            "_type": "Outer",
            "name": "outside",
            "middle": [
               {
                  "_type": "Middle",
                  "name": "first",
                  "inner": [
                     {
                        "_type": "Inner",
                        "name": "a"
                     },
                     {
                        "_type": "Inner",
                        "name": "b"
                     }
                  ]
               },
               {
                  "_type": "Middle",
                  "name": "second",
                  "inner": [
                     {
                        "_type": "Inner",
                        "name": "c"
                     }
                  ]
               }
            ]
         }""";
      byte[] protobuf = ProtobufUtil.fromCanonicalJSON(ctx, new StringReader(json));
      String converted = ProtobufUtil.toCanonicalJSON(ctx, protobuf);
      assertValid(converted);
      assertEquals(json.replaceAll("[\\s\\n]+", ""), converted);
   }

   @Test
   public void testThreeLevelNestedRepeatedSameFieldNumber() throws Exception {
      SerializationContext ctx = ProtobufUtil.newSerializationContext();
      final String protoDefinition = """
         syntax = "proto2";
         message L1 {
             optional string name=1;
             repeated L2 items=2;
         }
         message L2 {
            optional string name=1;
            repeated L3 items=2;
         }
         message L3 {
            optional string name=1;
            repeated L4 items=2;
         }
         message L4 {
            optional string name=1;
         }""";
      ctx.registerProtoFiles(FileDescriptorSource.fromString("deep_nesting.proto", protoDefinition));

      final String json = """
         {
            "_type": "L1",
            "name": "level1",
            "items": [
               {
                  "_type": "L2",
                  "name": "level2",
                  "items": [
                     {
                        "_type": "L3",
                        "name": "level3",
                        "items": [
                           {
                              "_type": "L4",
                              "name": "level4"
                           }
                        ]
                     }
                  ]
               }
            ]
         }""";
      byte[] protobuf = ProtobufUtil.fromCanonicalJSON(ctx, new StringReader(json));
      String converted = ProtobufUtil.toCanonicalJSON(ctx, protobuf);
      assertValid(converted);
      assertEquals(json.replaceAll("[\\s\\n]+", ""), converted);
   }

   @Test
   public void testNestedRepeatedWithPrimitiveSibling() throws Exception {
      SerializationContext ctx = ProtobufUtil.newSerializationContext();
      final String protoDefinition = """
         syntax = "proto2";
         message Parent {
             optional string name=1;
             repeated Child children=2;
         }
         message Child {
            optional string name=1;
            repeated Grandchild grandchildren=2;
            repeated string tags=3;
         }
         message Grandchild {
            optional string name=1;
         }""";
      ctx.registerProtoFiles(FileDescriptorSource.fromString("mixed_repeated.proto", protoDefinition));

      final String json = """
         {
            "_type": "Parent",
            "name": "root",
            "children": [
               {
                  "_type": "Child",
                  "name": "child1",
                  "grandchildren": [
                     {
                        "_type": "Grandchild",
                        "name": "gc1"
                     },
                     {
                        "_type": "Grandchild",
                        "name": "gc2"
                     }
                  ],
                  "tags": ["x","y"]
               }
            ]
         }""";
      byte[] protobuf = ProtobufUtil.fromCanonicalJSON(ctx, new StringReader(json));
      String converted = ProtobufUtil.toCanonicalJSON(ctx, protobuf);
      assertValid(converted);
      assertEquals(json.replaceAll("[\\s\\n]+", ""), converted);
   }

   @Test
   public void testRepeatedPrimitiveHighFieldNumber() throws Exception {
      SerializationContext ctx = ProtobufUtil.newSerializationContext();
      final String protoDefinition = """
         syntax = "proto2";
         message TestEntity {
             optional string name=1;
             repeated int64 partnerMarketIds=92;
         }""";
      ctx.registerProtoFiles(FileDescriptorSource.fromString("test_high_field.proto", protoDefinition));

      final String json = """
         {
            "_type": "TestEntity",
            "name": "test",
            "partnerMarketIds": [9144708688613475102,1234567890123456789]
         }""";
      byte[] protobuf = ProtobufUtil.fromCanonicalJSON(ctx, new StringReader(json));
      String converted = ProtobufUtil.toCanonicalJSON(ctx, protobuf);
      assertValid(converted);
      assertEquals(json.replaceAll("[\\s\\n]+", ""), converted);
   }

   @Test
   public void testSchemaWithRepeatedFieldsSameNames() throws Exception {
      SerializationContext ctx = ProtobufUtil.newSerializationContext();
      final String protoDefinition =
         """
            syntax = "proto2";
            message ParentEntity {
                required string value=1;
                repeated ChildEntity child=2;
            }
            message ChildEntity {
               required string child=1;
               required string name=2;
               required string surname=3;
            }
            """;
      ctx.registerProtoFiles(FileDescriptorSource.fromString("parent_child_definition.proto", protoDefinition));

      final String jsonWithNestedWithType = """
         {
            "_type": "ParentEntity",
            "value": "Rosa",
            "child": [
               {
                  "_type": "ChildEntity",
                  "child":"Rosita",
                  "name": "Rosa",
                  "surname":"Rosae"
               }
            ]
         }""";
      byte[] protobuf = ProtobufUtil.fromCanonicalJSON(ctx, new StringReader(jsonWithNestedWithType));
      String converted = ProtobufUtil.toCanonicalJSON(ctx, protobuf);
      assertValid(converted);
      assertEquals(jsonWithNestedWithType.replaceAll("[\\s\\n]+", ""), converted);

      final String jsonWithNestedWithTypeWithoutType = """
          {
            "_type": "ParentEntity",
            "value": "Rosa",
            "child": [
               {
                  "child":"Rosita",
                  "name": "Rosa",
                  "surname":"Rosae"
               }
            ]
         }""";
      protobuf = ProtobufUtil.fromCanonicalJSON(ctx, new StringReader(jsonWithNestedWithTypeWithoutType));
      converted = ProtobufUtil.toCanonicalJSON(ctx, protobuf);
      assertValid(converted);
      assertEquals(jsonWithNestedWithType.replaceAll("[\\s\\n]+", ""), converted);
   }


   @Test
   public void testJsonSerializationWithoutMarshaller() throws Exception {
      SerializationContext ctx = ProtobufUtil.newSerializationContext();
      final String protoDefinition =
         """
            syntax = "proto2";
            message Person {
               optional string name = 1;

               message Address {
                 optional string street = 1;
                 optional string city = 2;
                 optional string zip = 3;
               }

               optional Address address = 2;
            }""";
      ctx.registerProtoFiles(FileDescriptorSource.fromString("person_definition.proto", protoDefinition));

      String json = "{\"_type\":\"Person\", \"name\":\"joe\", \"address\":{\"_type\":\"Person.Address\", \"street\":\"\", \"city\":\"London\", \"zip\":\"0\"}}";
      byte[] protobuf = ProtobufUtil.fromCanonicalJSON(ctx, new StringReader(json));
      String converted = ProtobufUtil.toCanonicalJSON(ctx, protobuf);
      assertValid(converted);
      assertEquals(json.replaceAll("[\\s\\n]+", ""), converted);
   }

   @Test
   public void testSchemaWithReservedJsonFieldsRoot() {
      SerializationContext ctx = ProtobufUtil.newSerializationContext();
      final String protoDefinition =
         """
            syntax = "proto2";
            message Person {
               optional string _type = 1;
               optional string name = 2;

               message Address {
                 optional string _type = 1;
                 optional string street = 2;
                 optional string city = 3;
                 optional string zip = 4;
               }

               optional Address address = 3;
            }""";
      ctx.registerProtoFiles(FileDescriptorSource.fromString("person_definition.proto", protoDefinition));

      String json = "{\"_type\":\"Person\", \"name\":\"joe\", \"address\":{\"_type\":\"Person.Address\", \"street\":\"\", \"city\":\"London\", \"zip\":\"0\"}}";
      String message = assertThrows(IllegalStateException.class, () -> ProtobufUtil.fromCanonicalJSON(ctx, new StringReader(json)))
         .getMessage();

      assertThat(message).contains("Message for 'Person'");
      assertThat(message).contains("Field number '1' has reserved name '_type'");

   }

   @Test
   public void testSchemaWithReservedJsonFieldsNested() {
      SerializationContext ctx = ProtobufUtil.newSerializationContext();
      final String protoDefinition =
         """
            syntax = "proto2";
            message Person {
               optional string name = 1;

               message Address {
                 optional string street = 1;
                 optional string _type = 2;
                 optional string city = 3;
                 optional string zip = 4;
               }

               optional Address address = 2;
            }""";
      ctx.registerProtoFiles(FileDescriptorSource.fromString("person_definition.proto", protoDefinition));

      String json = "{\"_type\":\"Person\", \"name\":\"joe\", \"address\":{\"_type\":\"Person.Address\", \"street\":\"\", \"city\":\"London\", \"zip\":\"0\"}}";
      String message = assertThrows(IllegalStateException.class, () -> ProtobufUtil.fromCanonicalJSON(ctx, new StringReader(json)))
         .getMessage();

      assertThat(message).contains("Message for 'Person.Address'");
      assertThat(message).contains("Field number '2' has reserved name '_type'");
   }

    @Test
    public void testMapWithNestedObjectValues() throws Exception {
       SerializationContext ctx = ProtobufUtil.newSerializationContext();
       final String protoDefinition = """
          syntax = "proto2";
          message RootAuthenticationSessionEntity {
             optional string realmId = 1;
             optional string id = 2;
             optional int64 timestamp = 3;
             map<string, AuthenticationSession> authenticationSessions = 4;
          }
          message AuthenticationSession {
             enum Action {
                AUTHENTICATE = 1;
             }
             enum ExecutionStatus {
                CHALLENGED = 1;
                ATTEMPTED = 2;
                SUCCESS = 3;
             }
             optional string clientUUID = 1;
             optional int64 timestamp = 2;
             optional string redirectUri = 3;
             optional Action action = 4;
             map<string, ExecutionStatus> executionStatus = 5;
             optional string protocol = 6;
             map<string, string> clientNotes = 7;
             map<string, string> authNotes = 8;
          }""";
       ctx.registerProtoFiles(FileDescriptorSource.fromString("keycloak_session.proto", protoDefinition));

       final String json = """
          {
             "_type": "RootAuthenticationSessionEntity",
             "realmId": "83e700f0-1049-4075-a228-155d2869d4a6",
             "id": "CAksZ3AQD1xfTZRECAP5x1aF",
             "timestamp": 1788826800,
             "authenticationSessions": {
                "rNQe4Of_sQM": {
                   "clientUUID": "c0d44283-b7e1-4f4c-9d34-d07d4309d0a0",
                   "timestamp": 1788826800,
                   "redirectUri": "http://localhost:8080/admin/master/console/",
                   "action": "AUTHENTICATE",
                   "executionStatus": {
                      "b7c18297-aa4d-401f-909e-e1117ffff85c": "CHALLENGED",
                      "a350caca-652e-4e76-956d-9625159bb45f": "ATTEMPTED"
                   },
                   "protocol": "openid-connect",
                   "clientNotes": {
                      "scope": "openid"
                   },
                   "authNotes": {
                      "auth_type": "code"
                   }
                }
             }
          }""";
       byte[] protobuf = ProtobufUtil.fromCanonicalJSON(ctx, new StringReader(json));
       String converted = ProtobufUtil.toCanonicalJSON(ctx, protobuf);
       assertValid(converted);
       assertEquals(json.replaceAll("[\\s\\n]+", ""), converted);
    }

    @Test
    public void testMapWithMultipleNestedObjectValues() throws Exception {
       SerializationContext ctx = ProtobufUtil.newSerializationContext();
       final String protoDefinition = """
          syntax = "proto2";
          message RootAuthenticationSessionEntity {
             optional string realmId = 1;
             map<string, AuthenticationSession> authenticationSessions = 2;
          }
          message AuthenticationSession {
             enum ExecutionStatus {
                CHALLENGED = 1;
                ATTEMPTED = 2;
             }
             optional string clientUUID = 1;
             optional int64 timestamp = 2;
             map<string, ExecutionStatus> executionStatus = 3;
          }""";
       ctx.registerProtoFiles(FileDescriptorSource.fromString("keycloak_sessions.proto", protoDefinition));

       final String json = """
          {
             "_type": "RootAuthenticationSessionEntity",
             "realmId": "83e700f0-1049-4075-a228-155d2869d4a6",
             "authenticationSessions": {
                "rNQe4Of_sQM": {
                   "clientUUID": "c0d44283-b7e1-4f4c-9d34-d07d4309d0a0",
                   "timestamp": 1788826800,
                   "executionStatus": {
                      "b7c18297-aa4d-401f-909e-e1117ffff85c": "CHALLENGED"
                   }
                },
                "anotherSession": {
                   "clientUUID": "a1c05359-e57b-492b-8b5c-9e4ba82e94a2",
                   "timestamp": 1788826900,
                   "executionStatus": {
                      "a350caca-652e-4e76-956d-9625159bb45f": "ATTEMPTED"
                   }
                }
             }
          }""";
       byte[] protobuf = ProtobufUtil.fromCanonicalJSON(ctx, new StringReader(json));
       String converted = ProtobufUtil.toCanonicalJSON(ctx, protobuf);
       assertValid(converted);
       assertEquals(json.replaceAll("[\\s\\n]+", ""), converted);
    }

    @Test
    public void testStructuredObject() throws IOException {
      SerializationContext ctx = ProtobufUtil.newSerializationContext();
      final String protoDefinition = """
         syntax = "proto2";
         package mypackage;
         message Commands {
            optional string verify = 1;
            optional string decrypt = 2;
         }
         message Mail {
            optional int64 id = 1;
            optional Authentication authentication = 2;
            optional Recipients recipients = 3;
            optional Template template = 4;
         }
         message Authentication {
            optional string senderName = 1;
            optional string senderEmailId = 2;
            optional string senderPassword = 3;
            optional string emailSmtpServer = 4;
            optional string emailServerPort = 5;
            required bool ssl = 6;
         }
         message CONFIGURATIONS {
            repeated Mail mails = 1;
            optional Commands commands = 2;
            optional int32 ttl1 = 3;
            optional int32 ttl2 = 4;
            optional Output output = 5;
         }
         message Output {
            optional string path = 1;
            optional int32 timeToLive = 2;
            optional string tempFilePath = 3;
            optional int32 maxRecordCount = 4;
         }
         message Template {
            optional string description = 1;
            optional string subject = 2;
            optional string body = 3;
         }
         message Recipients {
            repeated string recipients = 1;
            repeated string recipientsCc = 2;
         }""";
      ctx.registerProtoFiles(FileDescriptorSource.fromString("configuration.proto", protoDefinition));

      String json = """
         {
           "_type": "mypackage.CONFIGURATIONS",
           "mails": [
             {
               "id": 1,
               "authentication": {
                 "senderName": "sender",
                 "senderEmailId": "user@domain.tld",
                 "senderPassword": "",
                 "emailSmtpServer": "smtp.domain.tld",
                 "emailServerPort": "25",
                 "ssl": false
               },
               "template": {
                 "description": "This is a test",
                 "subject": "This is a test",
                 "body": "This is a test"
               }
             },
             {
               "id": 2,
               "authentication": {
                 "senderName": "sender",
                 "senderEmailId": "user@domain.tld",
                 "senderPassword": "",
                 "emailSmtpServer": "smtp.domain.tld",
                 "emailServerPort": "25",
                 "ssl": false
               },
               "template": {
                 "description": "This is a test",
                 "subject": "This is a test",
                 "body": "This is a test"
               }
             },
             {
               "id": 3,
               "authentication": {
                 "senderName": "sender",
                 "senderEmailId": "user@domain.tld",
                 "senderPassword": "",
                 "emailSmtpServer": "smtp.domain.tld",
                 "emailServerPort": "25",
                 "ssl": false
               },
               "recipients": {
                 "recipients": [
                   "recipient@domain.tld"
                 ]
               },
               "template": {
                 "description": "This is a test",
                 "subject": "This is a test",
                 "body": "This is a test"
               }
             },
             {
               "id": 4,
               "authentication": {
                 "senderName": "sender",
                 "senderEmailId": "user@domain.tld",
                 "senderPassword": "",
                 "emailSmtpServer": "smtp.domain.tld",
                 "emailServerPort": "25",
                 "ssl": false
               },
               "template": {
                 "description": "This is a test",
                 "subject": "This is a test",
                 "body": "This is a test"
               }
             }
           ],
           "commands": {
             "verify": "verify-command",
             "decrypt": "decrypt-command"
           },
           "ttl1": 540,
           "ttl2": 30,
           "output": {
             "path": "/report",
             "timeToLive": 540,
             "tempFilePath": "/report/temp",
             "maxRecordCount": 5000000
           }
         }""";
      byte[] protobuf = ProtobufUtil.fromCanonicalJSON(ctx, new StringReader(json));
      String converted = ProtobufUtil.toCanonicalJSON(ctx, protobuf);
      assertValid(converted);
   }

   // ---- Additional mutation-coverage tests ----

   @Test
   public void testWriteToNullObject() throws Exception {
      ImmutableSerializationContext ctx = createContext();
      assertThrows(NullPointerException.class, () -> ProtobufUtil.toByteArray(ctx, null));
   }

   @Test
   public void testToByteBuffer() throws Exception {
      ImmutableSerializationContext ctx = createContext();
      Account account = createAccount();

      java.nio.ByteBuffer buffer = ProtobufUtil.toByteBuffer(ctx, account);
      byte[] bytes = new byte[buffer.remaining()];
      buffer.get(bytes);

      Account result = ProtobufUtil.fromByteArray(ctx, bytes, Account.class);
      assertEquals(account, result);
   }

   @Test
   public void testFromByteBuffer() throws Exception {
      ImmutableSerializationContext ctx = createContext();
      Account account = createAccount();

      byte[] bytes = ProtobufUtil.toByteArray(ctx, account);
      java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(bytes);

      Account result = ProtobufUtil.fromByteBuffer(ctx, buffer, Account.class);
      assertEquals(account, result);
   }

   @Test
   public void testFromEnumClass() throws Exception {
      ImmutableSerializationContext ctx = createContext();
      byte[] bytes = ProtobufUtil.toByteArray(ctx, createAccount());
      assertThrows(IllegalArgumentException.class, () -> ProtobufUtil.fromByteArray(ctx, bytes, Account.Currency.class));
   }

    @Test
    public void testEstimateSize() throws Exception {
       ImmutableSerializationContext ctx = createContext();
       Account account = createAccount();

       int estimated = ProtobufUtil.estimateSize(ctx, account);
       int actual = ProtobufUtil.toByteArray(ctx, account).length;
       assertTrue(estimated >= actual, "Estimated size " + estimated + " should be >= actual " + actual);
    }

    @Test
    public void testRepeatedFieldFirstInObject() throws Exception {
       SerializationContext ctx = ProtobufUtil.newSerializationContext();
       final String protoDefinition = """
          syntax = "proto2";
          message Outer {
              optional string name=1;
              optional Inner inner=2;
          }
          message Inner {
              repeated string tags=1;
          }""";
       ctx.registerProtoFiles(FileDescriptorSource.fromString("repeated_first.proto", protoDefinition));

       final String json = """
          {
             "_type": "Outer",
             "name": "a",
             "inner": {"tags": ["x","y"]}
          }""";
       byte[] protobuf = ProtobufUtil.fromCanonicalJSON(ctx, new StringReader(json));
       String converted = ProtobufUtil.toCanonicalJSON(ctx, protobuf);
       assertValid(converted);
       assertEquals(json.replaceAll("[\\s\\n]+", ""), converted);
    }

    @Test
    public void testSplitJoinWrappedMessageRoundTrip() throws Exception {
       ImmutableSerializationContext ctx = createContext();

       User user = new User();
       user.setId(1);
       user.setName("John");
       byte[] wrapped = ProtobufUtil.toWrappedByteArray(ctx, user);

       ProtobufUtil.WrappedMessageParts parts = ProtobufUtil.splitWrappedMessage(wrapped);
       // User is registered with a numeric type id
       assertEquals(100042, parts.typeId());
       assertNull(parts.typeName());

       // joining the parts reproduces the original envelope byte-for-byte
       byte[] joined = ProtobufUtil.joinWrappedMessage(null, parts.typeId(), parts.message());
       assertArrayEquals(wrapped, joined);
       User decoded = ProtobufUtil.fromWrappedByteArray(ctx, joined);
       assertEquals(1, decoded.getId());
       assertEquals("John", decoded.getName());
    }

    @Test
    public void testSplitJoinWithTypeName() throws Exception {
       byte[] inner = new byte[]{0x0A, 0x03, 'a', 'b', 'c'};
       byte[] wrapped = ProtobufUtil.joinWrappedMessage("sample_bank_account.User", null, inner);

       ProtobufUtil.WrappedMessageParts parts = ProtobufUtil.splitWrappedMessage(wrapped);
       assertEquals("sample_bank_account.User", parts.typeName());
       assertNull(parts.typeId());
       assertArrayEquals(inner, parts.message());

       assertArrayEquals(wrapped, ProtobufUtil.joinWrappedMessage(parts.typeName(), null, parts.message()));
    }

    @Test
    public void testSplitIgnoresUnknownEnvelopeFields() throws Exception {
       ImmutableSerializationContext ctx = createContext();
       User user = new User();
       user.setId(1);
       user.setName("John");
       Integer typeId = ctx.getDescriptorByName("sample_bank_account.User").getTypeId();
       byte[] inner = ProtobufUtil.toByteArray(ctx, user);

       // typeId, genuinely unknown envelope fields (varint, fixed64, group), then the wrapped message
       byte[] unknown = new byte[]{
             (byte) 0xA0, 0x06, 0x09,                              // unknown field 100 (varint) = 9
             (byte) 0xA9, 0x06, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, // unknown field 101 (fixed64)
             (byte) 0xB3, 0x06, 0x08, 0x09, (byte) 0xB4, 0x06      // unknown field 102 (group) { 1: 9 }
       };
       byte[] wrapped = concat(concat(concat(
             varint((WrappedMessage.WRAPPED_TYPE_ID << 3) | WireType.WIRETYPE_VARINT), varint(typeId)),
             unknown), messageField(inner));

       ProtobufUtil.WrappedMessageParts parts = ProtobufUtil.splitWrappedMessage(wrapped);
       assertEquals(typeId, parts.typeId());
       assertNull(parts.typeName());
       assertArrayEquals(inner, parts.message());

       // the unknown envelope fields are not carried over, but the joined envelope is readable
       byte[] joined = ProtobufUtil.joinWrappedMessage(null, parts.typeId(), parts.message());
       User decoded = ProtobufUtil.fromWrappedByteArray(ctx, joined);
       assertEquals(user.getId(), decoded.getId());
       assertFalse(Arrays.equals(wrapped, joined));
    }

    @Test
    public void testSplitOneofLastFieldWins() throws Exception {
       byte[] name = new byte[]{(byte) 0x82, 0x01, 0x03, 'a', 'b', 'c'};
       byte[] id = new byte[]{(byte) 0x98, 0x01, 0x2A};
       byte[] message = messageField(new byte[]{0x08, 0x01});

       // type name first, type id second: the id wins
       ProtobufUtil.WrappedMessageParts parts = ProtobufUtil.splitWrappedMessage(concat(concat(name, id), message));
       assertEquals(42, parts.typeId());
       assertNull(parts.typeName());
       assertArrayEquals(new byte[]{0x08, 0x01}, parts.message());
       // type id first, type name second: the name wins
       ProtobufUtil.WrappedMessageParts parts2 = ProtobufUtil.splitWrappedMessage(concat(concat(id, name), message));
       assertEquals("abc", parts2.typeName());
       assertNull(parts2.typeId());
    }

    @Test
    public void testSplitAcceptsHighFieldNumbers() throws Exception {
       // field numbers 2^28 (tag 0x80000000) and 2^29 - 1 (tag 0xFFFFFFF8) are legal
       byte[] unknown = new byte[]{
             (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, 0x08, 0x01,
             (byte) 0xF8, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0x0F, 0x02
       };
       // no message: accepted and reported as not a wrapped message
       assertTrue(ProtobufUtil.trySplitWrappedMessage(unknown).isEmpty());

       byte[] wrapped = concat(unknown, concat(concat(
             varint((WrappedMessage.WRAPPED_TYPE_ID << 3) | WireType.WIRETYPE_VARINT), varint(42)),
             messageField(new byte[]{0x08, 0x01})));
       ProtobufUtil.WrappedMessageParts parts = ProtobufUtil.splitWrappedMessage(wrapped);
       assertEquals(42, parts.typeId());
       assertArrayEquals(new byte[]{0x08, 0x01}, parts.message());
    }

    @Test
    public void testSplitNonMessageEnvelopesHaveNoMessage() throws Exception {
       byte[][] envelopes = {
             new byte[]{0x28, 0x2A},                                     // wrapped int32 42
             new byte[]{0x4A, 0x01, 'x'},                                 // wrapped string "x"
             new byte[]{(byte) 0x98, 0x01, 0x2A, (byte) 0x90, 0x01, 0x01}, // wrapped enum 1 with typeId
             new byte[]{(byte) 0xD0, 0x01, 0x01},                         // wrappedEmpty marker
             new byte[0],                                                 // top level null: empty envelope
             new byte[]{(byte) 0xD8, 0x01, 0x00, (byte) 0xE8, 0x01, 0x01,
                        (byte) 0xF2, 0x01, 0x00}                          // container: size 0, typeId 1
       };
       for (byte[] envelope : envelopes) {
          assertTrue(ProtobufUtil.trySplitWrappedMessage(envelope).isEmpty(), Arrays.toString(envelope));
          assertThrows(IllegalArgumentException.class, () -> ProtobufUtil.splitWrappedMessage(envelope));
       }
    }

    @Test
    public void testSplitContainerEnvelopeWithElementsHasNoMessage() throws Exception {
       // A list/array envelope as the writer produces it: container size, container type id, the
       // container's own message, and then one wrapped entry per element in the same envelope. The
       // per-element entries reuse WRAPPED_MESSAGE, so they must not be mistaken for a wrapped message.
       byte[] envelope = concat(new byte[]{
             (byte) 0xD8, 0x01, 0x01,                                     // container size: 1
             (byte) 0xE8, 0x01, 0x01,                                     // container typeId: 1
             (byte) 0xF2, 0x01, 0x00                                      // container message (empty)
       }, new byte[]{
             (byte) 0x98, 0x01, 0x01,                                     // element typeId: 1
             (byte) 0x8A, 0x01, 0x02, 0x08, 0x01                          // element message { x: 1 }
       });

       assertTrue(ProtobufUtil.trySplitWrappedMessage(envelope).isEmpty(),
             "a container with elements is not a wrapped message");
       assertThrows(IllegalArgumentException.class, () -> ProtobufUtil.splitWrappedMessage(envelope));
    }

    @Test
    public void testSplitRejectsInvalidWrappedMessages() {
       // a wrapped message without a type discriminator
       assertThrows(MalformedProtobufException.class,
             () -> ProtobufUtil.splitWrappedMessage(new byte[]{(byte) 0x8A, 0x01, 0x02, 0x08, 0x01}));
       // a message accompanied by another member of the scalarOrMessage oneof
       assertThrows(MalformedProtobufException.class, () -> ProtobufUtil.splitWrappedMessage(new byte[]{
             0x28, 0x2A, (byte) 0x98, 0x01, 0x2A, (byte) 0x8A, 0x01, 0x02, 0x08, 0x01}));
       // a type id wider than uint32
       assertThrows(MalformedProtobufException.class, () -> ProtobufUtil.splitWrappedMessage(new byte[]{
             (byte) 0x98, 0x01, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, 0x01}));
    }

    @Test
    public void testJoinWrappedMessageValidation() throws Exception {
       assertThrows(IllegalArgumentException.class,
             () -> ProtobufUtil.joinWrappedMessage("sample_bank_account.User", 42, new byte[0]));
       assertThrows(IllegalArgumentException.class,
             () -> ProtobufUtil.joinWrappedMessage(null, null, new byte[0]));
       assertThrows(NullPointerException.class,
             () -> ProtobufUtil.joinWrappedMessage("sample_bank_account.User", null, null));

       // an empty message is a valid wrapped message
       byte[] joined = ProtobufUtil.joinWrappedMessage("sample_bank_account.User", null, new byte[0]);
       ProtobufUtil.WrappedMessageParts parts = ProtobufUtil.splitWrappedMessage(joined);
       assertEquals("sample_bank_account.User", parts.typeName());
       assertArrayEquals(new byte[0], parts.message());
    }

    @Test
    public void testWrappedMessagePartsValidation() {
       assertThrows(IllegalArgumentException.class,
             () -> new ProtobufUtil.WrappedMessageParts(null, null, new byte[0]));
       assertThrows(IllegalArgumentException.class,
             () -> new ProtobufUtil.WrappedMessageParts("sample_bank_account.User", 1, new byte[0]));
       assertThrows(NullPointerException.class,
             () -> new ProtobufUtil.WrappedMessageParts("sample_bank_account.User", null, null));
    }

    private static byte[] messageField(byte[] message) {
       return concat(concat(
             varint((WrappedMessage.WRAPPED_MESSAGE << 3) | WireType.WIRETYPE_LENGTH_DELIMITED),
             varint(message.length)), message);
    }

    private static byte[] varint(long value) {
       byte[] buffer = new byte[10];
       int size = 0;
       while ((value & ~0x7FL) != 0) {
          buffer[size++] = (byte) ((value & 0x7F) | 0x80);
          value >>>= 7;
       }
       buffer[size++] = (byte) value;
       return Arrays.copyOf(buffer, size);
    }

    private static byte[] concat(byte[] a, byte[] b) {
       byte[] out = new byte[a.length + b.length];
       System.arraycopy(a, 0, out, 0, a.length);
       System.arraycopy(b, 0, out, a.length, b.length);
       return out;
    }

    @Test
    public void testSplitMalformedWrapped() throws Exception {
       // truncated typeId varint
      assertThrows(MalformedProtobufException.class, () -> ProtobufUtil.splitWrappedMessage(new byte[]{(byte) 0x98, 0x01, (byte) 0xEE}));
       // message length longer than the remaining bytes
       assertThrows(MalformedProtobufException.class, () -> ProtobufUtil.splitWrappedMessage(new byte[]{(byte) 0x8A, 0x01, 0x05, 0x0A}));
       // unterminated group in the envelope
       assertThrows(MalformedProtobufException.class, () -> ProtobufUtil.splitWrappedMessage(new byte[]{0x3B, 0x08, 0x09}));
       // length inside a group whose int cast is negative (2^31) must not move the position out of bounds
       assertThrows(MalformedProtobufException.class, () -> ProtobufUtil.splitWrappedMessage(
             new byte[]{0x3B, 0x0A, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, 0x08}));
       // length inside a group that points back at the tag start must not loop forever
       assertThrows(MalformedProtobufException.class, () -> ProtobufUtil.splitWrappedMessage(
             new byte[]{0x3B, 0x0A, (byte) 0xF5, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0x01}));
       // fixed64 field with fewer than 8 remaining bytes
       assertThrows(MalformedProtobufException.class, () -> ProtobufUtil.splitWrappedMessage(
             new byte[]{(byte) 0x91, 0x02, 0x01, 0x02, 0x03, 0x04}));
       // END_GROUP field number does not match the open group
       assertThrows(MalformedProtobufException.class, () -> ProtobufUtil.splitWrappedMessage(
             new byte[]{0x3B, 0x08, 0x09, 0x44}));
       // length near Long.MAX_VALUE overflows a pos+length bounds check; must not escape as an unchecked exception
       assertThrows(MalformedProtobufException.class, () -> ProtobufUtil.splitWrappedMessage(
             new byte[]{(byte) 0x8A, 0x01, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF,
                   (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0x00}));
       // field number above the protobuf maximum (2^29 - 1)
       assertThrows(MalformedProtobufException.class, () -> ProtobufUtil.splitWrappedMessage(
             new byte[]{(byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, 0x10}));
       // a tag wider than 32 bits must not be truncated into a valid low field number (2^32 + 16 here)
       assertThrows(MalformedProtobufException.class, () -> ProtobufUtil.splitWrappedMessage(new byte[]{
             (byte) 0x82, (byte) 0x81, (byte) 0x80, (byte) 0x80, (byte) 0x80, 0x01, 0x03, 'a', 'b', 'c'}));
       // the same out-of-range tag nested in a group body is rejected too
       assertThrows(MalformedProtobufException.class, () -> ProtobufUtil.splitWrappedMessage(new byte[]{
             0x3B, (byte) 0x82, (byte) 0x81, (byte) 0x80, (byte) 0x80, (byte) 0x80, 0x01, 0x03, 'a', 'b', 'c', 0x3C}));
       // a length varint overflowing 64 bits (2^64) must not wrap to a zero length
       assertThrows(MalformedProtobufException.class, () -> ProtobufUtil.splitWrappedMessage(concat(
             new byte[]{(byte) 0x98, 0x01, 0x2A}, concat(new byte[]{(byte) 0x8A, 0x01}, concat(
                   new byte[]{(byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80,
                              (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80}, new byte[]{0x02})))));
       // an overflowing tag must not wrap to a valid low field number (field 50 here)
       assertThrows(MalformedProtobufException.class, () -> ProtobufUtil.trySplitWrappedMessage(
             new byte[]{(byte) 0x90, (byte) 0x83, (byte) 0x80, (byte) 0x80, (byte) 0x80,
                        (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, 0x02, 0x07}));
    }

    @Test
    public void testSplitAcceptsTenByteVarintValue() throws Exception {
       // unknown envelope field 50, varint value Long.MIN_VALUE (valid ten-byte encoding)
       byte[] tenByteValue = new byte[]{
             (byte) 0x90, 0x03, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80,
             (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, 0x01
       };
       byte[] wrapped = concat(tenByteValue, concat(
             new byte[]{(byte) 0x98, 0x01, 0x2A},
             new byte[]{(byte) 0x8A, 0x01, 0x02, 0x08, 0x01}));
       ProtobufUtil.WrappedMessageParts parts = ProtobufUtil.splitWrappedMessage(wrapped);
       assertEquals(42, parts.typeId());
       assertArrayEquals(new byte[]{0x08, 0x01}, parts.message());
    }

    @Test
    public void testWrappedMessagePartsValueSemanticsAndDefensiveCopies() throws Exception {
       byte[] inner = new byte[]{0x0A, 0x01, 0x7A};
       byte[] wrapped = ProtobufUtil.joinWrappedMessage("sample_bank_account.User", null, inner);

       ProtobufUtil.WrappedMessageParts first = ProtobufUtil.splitWrappedMessage(wrapped);
       ProtobufUtil.WrappedMessageParts second = ProtobufUtil.splitWrappedMessage(wrapped);

       // record value semantics: byte[] components compare by content, not identity
       assertEquals(first, second);
       assertEquals(first.hashCode(), second.hashCode());
       assertTrue(first.toString().contains("sample_bank_account.User"));

       // array components are copied on access, so they cannot be used to mutate the parts
       byte[] message = first.message();
       assertNotSame(message, first.message());
       message[0] = 0x7F;
       assertArrayEquals(inner, first.message());
    }
}
