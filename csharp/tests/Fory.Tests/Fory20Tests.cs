// Licensed to the Apache Software Foundation (ASF) under one
// or more contributor license agreements.  See the NOTICE file
// distributed with this work for additional information
// regarding copyright ownership.  The ASF licenses this file
// to you under the Apache License, Version 2.0 (the
// "License"); you may not use this file except in compliance
// with the License.  You may obtain a copy of the License at
//
//   http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied.  See the License for the
// specific language governing permissions and limitations
// under the License.

using ForyRuntime = Apache.Fory.Fory;

namespace Apache.Fory.Tests;

public enum UnregPlayer
{
    Java = 0,
    Flash = 1,
}

public enum UnregImageSize
{
    Small = 0,
    Large = 1,
}

[ForyStruct]
public sealed class UnregMedia
{
    public string Uri { get; set; } = string.Empty;
    public string Title { get; set; } = string.Empty;
    public int Width { get; set; }
    public int Height { get; set; }
    public string Format { get; set; } = string.Empty;
    public long Duration { get; set; }
    public long Size { get; set; }
    public int Bitrate { get; set; }
    public bool HasBitrate { get; set; }
    public List<string> Persons { get; set; } = [];
    public UnregPlayer Player { get; set; }
    public string Copyright { get; set; } = string.Empty;
}

[ForyStruct]
public sealed class UnregImage
{
    public string Uri { get; set; } = string.Empty;
    public string Title { get; set; } = string.Empty;
    public int Width { get; set; }
    public int Height { get; set; }
    public UnregImageSize Size { get; set; }
}

[ForyStruct]
public sealed class UnregMediaContent
{
    public UnregMedia Media { get; set; } = new();
    public List<UnregImage> Images { get; set; } = [];
}

[ForyStruct(Evolving = false)]
public sealed class UnregNonEvolvingPoint
{
    public int X { get; set; }
    public int Y { get; set; }
}

[ForyStruct]
public sealed class UnregPoint2D
{
    public int X { get; set; }
    public int Y { get; set; }
}

[ForyStruct]
public sealed class UnregVector2D
{
    public int X { get; set; }
    public int Y { get; set; }
}

[ForyStruct]
public sealed class UnregVector2DEvolved
{
    public long X { get; set; }
    public int Y { get; set; }
    public string Tag { get; set; } = "default";
}

[ForyStruct]
public sealed class UnregGeometryPair
{
    public UnregPoint2D Origin { get; set; } = new();
    public UnregVector2D Velocity { get; set; } = new();
}

[ForyStruct]
public sealed class UnregGeometryEvolvedPair
{
    public UnregPoint2D Origin { get; set; } = new();
    public UnregVector2DEvolved Velocity { get; set; } = new();
}

[ForyStruct]
public sealed class UnregDynamicPair
{
    public UnregPoint2D Origin { get; set; } = new();
    public object? Extra { get; set; }
}

[ForyStruct]
public sealed class UnregNode
{
    public int Id { get; set; }
    public UnregNode? Next { get; set; }
}

[ForyStruct]
public sealed class UnregSkipSender
{
    public int Keep { get; set; }
    public UnregPoint2D? Removed { get; set; }
    public UnregPoint2D? RemovedRef { get; set; }
}

[ForyStruct]
public sealed class UnregSkipReceiver
{
    public int Keep { get; set; }
}

[ForyStruct]
public sealed class UnregRefMismatchReceiver
{
    public int Keep { get; set; }
    public UnregPoint2D? RemovedRef { get; set; }
}

[ForyUnion]
public abstract partial class UnregShapeUnion
{
    [ForyCase(0)]
    public sealed class PointCase(UnregPoint2D value) : UnregShapeUnion
    {
        public UnregPoint2D Value { get; } = value;
    }

    [ForyCase(1)]
    public sealed class NameCase(string value) : UnregShapeUnion
    {
        public string Value { get; } = value;
    }

    [ForyUnknownCase]
    public sealed class Unknown(UnknownCase value) : UnregShapeUnion
    {
        public UnknownCase Value { get; } = value;
    }
}

[ForyStruct(Evolving = false)]
public sealed class UnregFixedChild
{
    public int Value { get; set; }
}

[ForyStruct]
public sealed class UnregNestedStructMetaHolder
{
    public UnregPoint2D Evolving { get; set; } = new();
    public UnregFixedChild Fixed { get; set; } = new();
    public List<UnregPoint2D> EvolvingList { get; set; } = [];
}

public sealed class Fory20Tests
{
    private static UnregMediaContent SampleMediaContent()
    {
        return new UnregMediaContent
        {
            Media = new UnregMedia
            {
                Uri = "http://javaone.com/keynote.ogg",
                Title = "Javaone Keynote",
                Width = 641,
                Height = 481,
                Format = "video/theora",
                Duration = 18_000_001,
                Size = 58_982_401,
                Bitrate = 262_144,
                HasBitrate = true,
                Persons = ["Bill Gates", "Steve Jobs"],
                Player = UnregPlayer.Flash,
                Copyright = "2009",
            },
            Images =
            [
                new UnregImage
                {
                    Uri = "http://javaone.com/keynote_huge.jpg",
                    Title = "Javaone Keynote",
                    Width = 32_000,
                    Height = 24_000,
                    Size = UnregImageSize.Large,
                },
                new UnregImage
                {
                    Uri = "http://javaone.com/keynote_small.jpg",
                    Title = "Javaone Keynote",
                    Width = 320,
                    Height = 240,
                    Size = UnregImageSize.Small,
                },
            ],
        };
    }

    private static void AssertMediaContentEqual(UnregMediaContent expected, UnregMediaContent actual)
    {
        Assert.Equal(expected.Media.Uri, actual.Media.Uri);
        Assert.Equal(expected.Media.Title, actual.Media.Title);
        Assert.Equal(expected.Media.Width, actual.Media.Width);
        Assert.Equal(expected.Media.Height, actual.Media.Height);
        Assert.Equal(expected.Media.Format, actual.Media.Format);
        Assert.Equal(expected.Media.Duration, actual.Media.Duration);
        Assert.Equal(expected.Media.Size, actual.Media.Size);
        Assert.Equal(expected.Media.Bitrate, actual.Media.Bitrate);
        Assert.Equal(expected.Media.HasBitrate, actual.Media.HasBitrate);
        Assert.Equal(expected.Media.Persons, actual.Media.Persons);
        Assert.Equal(expected.Media.Player, actual.Media.Player);
        Assert.Equal(expected.Media.Copyright, actual.Media.Copyright);
        Assert.Equal(expected.Images.Count, actual.Images.Count);
        for (int i = 0; i < expected.Images.Count; i++)
        {
            Assert.Equal(expected.Images[i].Uri, actual.Images[i].Uri);
            Assert.Equal(expected.Images[i].Title, actual.Images[i].Title);
            Assert.Equal(expected.Images[i].Width, actual.Images[i].Width);
            Assert.Equal(expected.Images[i].Height, actual.Images[i].Height);
            Assert.Equal(expected.Images[i].Size, actual.Images[i].Size);
        }
    }

    private static ForyRuntime BuildMediaFory(string mode, bool compatible, bool trackRef)
    {
        ForyRuntime fory = ForyRuntime.Builder()
            .Compatible(compatible)
            .TrackRef(trackRef)
            .Build();
        if (mode == "id")
        {
            fory.Register<UnregPlayer>(101);
            fory.Register<UnregImageSize>(102);
            fory.Register<UnregMedia>(103);
            fory.Register<UnregImage>(104);
            fory.Register<UnregMediaContent>(105);
        }
        else if (mode == "name")
        {
            fory.Register<UnregPlayer>("bench", "Player");
            fory.Register<UnregImageSize>("bench", "Size");
            fory.Register<UnregMedia>("bench", "Media");
            fory.Register<UnregImage>("bench", "Image");
            fory.Register<UnregMediaContent>("bench", "MediaContent");
        }

        return fory;
    }

    [Fact]
    public void RootHeaderProtocolGen2AndRejection()
    {
        ForyRuntime fory = ForyRuntime.Builder().Compatible(true).Build();
        byte[] bytes = fory.Serialize(42);
        Assert.Equal((byte)0x41, bytes[0]);
        Assert.Equal(42, fory.Deserialize<int>(bytes));

        foreach (byte bad in new byte[] { 0x00, 0x01, 0x40, 0x43, 0x81, 0xC1 })
        {
            byte[] copy = [.. bytes];
            copy[0] = bad;
            Assert.Throws<InvalidDataException>(() => fory.Deserialize<int>(copy));
        }
    }

    [Fact]
    public void TypeMetaWireEncodingAllIdentityKindsAndIdentityOnly()
    {
        TypeMetaFieldInfo[] fields =
        [
            new TypeMetaFieldInfo(-1, "x", new TypeMetaFieldType((uint)TypeId.VarInt32, false)),
            new TypeMetaFieldInfo(-1, "y", new TypeMetaFieldType((uint)TypeId.VarInt32, false)),
        ];

        TypeMeta unbound = new(
            (uint)TypeId.CompatibleStruct,
            null,
            MetaString.Empty('.', '_'),
            MetaString.Empty('$', '_'),
            IdentityKind.Unbound,
            fields);
        byte[] unboundEncoded = unbound.Encode();
        TypeMeta unboundDecoded = TypeMeta.Decode(unboundEncoded);
        Assert.Equal(IdentityKind.Unbound, unboundDecoded.IdentityKind);
        Assert.Equal((uint)TypeId.CompatibleStruct, unboundDecoded.TypeId);
        Assert.Null(unboundDecoded.UserTypeId);
        Assert.Equal(2, unboundDecoded.Fields.Count);

        TypeMeta byId = new(
            (uint)TypeId.CompatibleStruct,
            42u,
            MetaString.Empty('.', '_'),
            MetaString.Empty('$', '_'),
            IdentityKind.ById,
            fields);
        byte[] byIdEncoded = byId.Encode();
        Assert.True(unboundEncoded.Length < byIdEncoded.Length);
        TypeMeta byIdDecoded = TypeMeta.Decode(byIdEncoded);
        Assert.Equal(IdentityKind.ById, byIdDecoded.IdentityKind);
        Assert.Equal(42u, byIdDecoded.UserTypeId);

        TypeMeta byName = new(
            (uint)TypeId.CompatibleStruct,
            null,
            MetaStringEncoder.Namespace.Encode("demo", TypeMetaEncodings.NamespaceMetaStringEncodings),
            MetaStringEncoder.TypeName.Encode("Point", TypeMetaEncodings.TypeNameMetaStringEncodings),
            IdentityKind.ByName,
            fields);
        TypeMeta byNameDecoded = TypeMeta.Decode(byName.Encode());
        Assert.Equal(IdentityKind.ByName, byNameDecoded.IdentityKind);
        Assert.Equal("demo", byNameDecoded.NamespaceName.Value);
        Assert.Equal("Point", byNameDecoded.TypeName.Value);

        // Identity-only NamedStruct / NamedEnum / NamedExt / NamedUnion carry bit7=0 and 0 fields.
        foreach (TypeId kind in new[] { TypeId.NamedEnum, TypeId.NamedStruct, TypeId.NamedExt, TypeId.NamedUnion })
        {
            TypeMeta idOnly = new(
                (uint)kind,
                null,
                MetaStringEncoder.Namespace.Encode("demo", TypeMetaEncodings.NamespaceMetaStringEncodings),
                MetaStringEncoder.TypeName.Encode("Kind", TypeMetaEncodings.TypeNameMetaStringEncodings),
                IdentityKind.ByName,
                []);
            byte[] encoded = idOnly.Encode();
            Assert.Equal(0, encoded[8] & TypeMetaConstants.FieldBearingFlag);
            TypeMeta decoded = TypeMeta.Decode(encoded);
            Assert.Equal((uint)kind, decoded.TypeId);
            Assert.Equal(IdentityKind.ByName, decoded.IdentityKind);
            Assert.Empty(decoded.Fields);
        }

        // Reserved identity_kind == 3 must be rejected on decode.
        byte[] badBody = [0b1110_0000];
        ByteWriter badWriter = new();
        ulong badHeader = ((ulong)12345 << 12) | 1UL;
        badWriter.WriteUInt64(badHeader);
        badWriter.WriteBytes(badBody);
        Assert.Throws<InvalidDataException>(() => TypeMeta.Decode(badWriter.ToArray()));
    }

    [Theory]
    [InlineData("unreg", "unreg", false, false)]
    [InlineData("unreg", "unreg", false, true)]
    [InlineData("unreg", "unreg", true, false)]
    [InlineData("unreg", "unreg", true, true)]
    [InlineData("unreg", "id", false, false)]
    [InlineData("unreg", "id", true, false)]
    [InlineData("unreg", "name", false, false)]
    [InlineData("unreg", "name", true, false)]
    [InlineData("id", "unreg", false, false)]
    [InlineData("id", "unreg", true, false)]
    [InlineData("name", "unreg", false, false)]
    [InlineData("name", "unreg", true, false)]
    [InlineData("id", "id", true, true)]
    [InlineData("name", "name", true, true)]
    public void MediaContentRegistrationMatrix(string writerMode, string readerMode, bool compatible, bool trackRef)
    {
        ForyRuntime writer = BuildMediaFory(writerMode, compatible, trackRef);
        ForyRuntime reader = BuildMediaFory(readerMode, compatible, trackRef);
        UnregMediaContent source = SampleMediaContent();

        byte[] bytes = writer.Serialize(source);
        Assert.Equal((byte)0x41, bytes[0]);

        // Run twice to exercise both cold miss and L0/L1/L2 cache hit paths.
        UnregMediaContent first = reader.Deserialize<UnregMediaContent>(bytes);
        UnregMediaContent second = reader.Deserialize<UnregMediaContent>(bytes);
        AssertMediaContentEqual(source, first);
        AssertMediaContentEqual(source, second);
    }

    [Fact]
    public void UnregisteredMediaContentIsSmallerThanRegisteredById()
    {
        ForyRuntime reg = BuildMediaFory("id", compatible: true, trackRef: false);
        ForyRuntime unreg = BuildMediaFory("unreg", compatible: true, trackRef: false);
        UnregMediaContent sample = SampleMediaContent();

        byte[] regBytes = reg.Serialize(sample);
        byte[] unregBytes = unreg.Serialize(sample);
        // 3 struct TypeMetas (MediaContent, Media, Image) each omit 1-byte user_type_id.
        Assert.Equal(regBytes.Length - 3, unregBytes.Length);
    }

    [Fact]
    public void Point2DAndVector2DDoNotCollideAndRejectDynamicAny()
    {
        ForyRuntime writer = ForyRuntime.Builder().Compatible(true).Build();
        ForyRuntime reader = ForyRuntime.Builder().Compatible(true).Build();

        UnregGeometryPair pair = new()
        {
            Origin = new UnregPoint2D { X = 11, Y = 22 },
            Velocity = new UnregVector2D { X = 33, Y = 44 },
        };
        byte[] bytes = writer.Serialize(pair);
        UnregGeometryPair decoded = reader.Deserialize<UnregGeometryPair>(bytes);
        Assert.Equal(11, decoded.Origin.X);
        Assert.Equal(22, decoded.Origin.Y);
        Assert.Equal(33, decoded.Velocity.X);
        Assert.Equal(44, decoded.Velocity.Y);

        // Second type in the pair has evolved schema (long X + extra Tag), sharing the same wire UNBOUND TypeMeta backref.
        UnregGeometryEvolvedPair evolved = reader.Deserialize<UnregGeometryEvolvedPair>(bytes);
        Assert.Equal(11, evolved.Origin.X);
        Assert.Equal(22, evolved.Origin.Y);
        Assert.Equal(33L, evolved.Velocity.X);
        Assert.Equal(44, evolved.Velocity.Y);
        Assert.Equal("default", evolved.Velocity.Tag);

        // Dynamic Any root MUST reject UNBOUND payload.
        byte[] pointBytes = writer.Serialize(new UnregPoint2D { X = 1, Y = 2 });
        Assert.Throws<TypeNotRegisteredException>(() => reader.Deserialize<object?>(pointBytes));

        // Dynamic Any field reusing UNBOUND backref MUST also reject.
        byte[] dynBytes = writer.Serialize(new UnregDynamicPair
        {
            Origin = new UnregPoint2D { X = 5, Y = 6 },
            Extra = new UnregPoint2D { X = 7, Y = 8 },
        });
        Assert.Throws<TypeNotRegisteredException>(() => reader.Deserialize<UnregDynamicPair>(dynBytes));
    }

    [Fact]
    public void UnregisteredContainersEnumsUnionsAndCyclicRefs()
    {
        ForyRuntime fory = ForyRuntime.Builder().Compatible(true).TrackRef(true).Build();

        // Top-level generic containers with unregistered elements.
        List<UnregPoint2D> list = [new() { X = 1, Y = 2 }, new() { X = 3, Y = 4 }];
        List<UnregPoint2D> decodedList = fory.Deserialize<List<UnregPoint2D>>(fory.Serialize(list));
        Assert.Equal(2, decodedList.Count);
        Assert.Equal(3, decodedList[1].X);

        Dictionary<string, UnregPoint2D> map = new() { ["a"] = new() { X = 9, Y = 10 } };
        Dictionary<string, UnregPoint2D> decodedMap = fory.Deserialize<Dictionary<string, UnregPoint2D>>(fory.Serialize(map));
        Assert.Equal(9, decodedMap["a"].X);

        // Unregistered enum and non-evolving struct.
        Assert.Equal(UnregPlayer.Flash, fory.Deserialize<UnregPlayer>(fory.Serialize(UnregPlayer.Flash)));
        UnregNonEvolvingPoint nep = fory.Deserialize<UnregNonEvolvingPoint>(
            fory.Serialize(new UnregNonEvolvingPoint { X = 7, Y = 8 }));
        Assert.Equal(7, nep.X);
        Assert.Equal(8, nep.Y);

        // Unregistered union with unregistered struct case payload (P0-4).
        UnregShapeUnion unionVal = new UnregShapeUnion.PointCase(new UnregPoint2D { X = 42, Y = 99 });
        UnregShapeUnion decodedUnion = fory.Deserialize<UnregShapeUnion>(fory.Serialize(unionVal));
        UnregShapeUnion.PointCase pointCase = Assert.IsType<UnregShapeUnion.PointCase>(decodedUnion);
        Assert.Equal(42, pointCase.Value.X);
        Assert.Equal(99, pointCase.Value.Y);

        // Cyclic unregistered references.
        UnregNode root = new() { Id = 1 };
        UnregNode child = new() { Id = 2, Next = root };
        root.Next = child;
        UnregNode decodedNode = fory.Deserialize<UnregNode>(fory.Serialize(root));
        Assert.Equal(1, decodedNode.Id);
        Assert.Equal(2, decodedNode.Next!.Id);
        Assert.Same(decodedNode, decodedNode.Next.Next);
    }

    [Fact]
    public void CompatibleSkipUnregisteredStructWithTrackedRefs()
    {
        ForyRuntime writer = ForyRuntime.Builder().Compatible(true).TrackRef(true).Build();
        ForyRuntime reader = ForyRuntime.Builder().Compatible(true).TrackRef(true).Build();

        UnregPoint2D shared = new() { X = 5, Y = 6 };
        byte[] payload = writer.Serialize(new UnregSkipSender
        {
            Keep = 77,
            Removed = shared,
            RemovedRef = shared,
        });

        // Both removed fields (including RefFlag.Ref back-reference) skip cleanly.
        UnregSkipReceiver skipped = reader.Deserialize<UnregSkipReceiver>(payload);
        Assert.Equal(77, skipped.Keep);

        // When a skipped field published the skip placeholder object and a later typed field
        // references that refId expecting UnregPoint2D, C# RefReader strictly rejects the mismatch.
        Assert.Throws<RefException>(() => reader.Deserialize<UnregRefMismatchReceiver>(payload));
    }

    [Fact]
    public void RegistrationFreezeAfterSuccessOrFailure()
    {
        ForyRuntime afterSuccess = ForyRuntime.Builder().Compatible(true).Build();
        _ = afterSuccess.Serialize(123);
        Assert.Throws<InvalidOperationException>(() => afterSuccess.Register<UnregPoint2D>(201));
        Assert.Throws<InvalidOperationException>(() => afterSuccess.Register<UnregPoint2D>("demo", "Point"));

        ForyRuntime afterFailedDeserialize = ForyRuntime.Builder().Compatible(true).Build();
        Assert.ThrowsAny<Exception>(() => afterFailedDeserialize.Deserialize<int>([0x01]));
        Assert.Throws<InvalidOperationException>(() => afterFailedDeserialize.Register<UnregPoint2D>(202));
    }

    [Fact]
    public void NestedEvolvingStructTypeMetaPreservesCompatibleStructId()
    {
        ForyRuntime fory = ForyRuntime.Builder().Compatible(true).Build();
        byte[] bytes = fory.Serialize(new UnregNestedStructMetaHolder());
        ByteReader reader = new(bytes);
        Assert.Equal((byte)0x41, reader.ReadUInt8());
        Assert.Equal((sbyte)-1, reader.ReadInt8());
        Assert.Equal((byte)TypeId.CompatibleStruct, reader.ReadUInt8());
        Assert.Equal(0u, reader.ReadVarUInt32());
        TypeMeta decoded = TypeMeta.Decode(reader);

        Dictionary<string, TypeMetaFieldType> byName = decoded.Fields.ToDictionary(
            f => f.FieldName,
            f => f.FieldType);
        Assert.Equal((uint)TypeId.CompatibleStruct, byName["evolving"].TypeId);
        Assert.Equal((uint)TypeId.Struct, byName["fixed"].TypeId);
        Assert.Equal((uint)TypeId.List, byName["evolving_list"].TypeId);
        Assert.Equal((uint)TypeId.CompatibleStruct, byName["evolving_list"].Generics[0].TypeId);
    }

    [Fact]
    public void DynamicAnyRejectsUnboundUnion()
    {
        ForyRuntime fory = ForyRuntime.Builder().Compatible(true).Build();
        // Header 0x41, NOT_NULL (-1), TypeId.Union (35), case_id 0, NULL (-3)
        byte[] unboundUnionBytes = [0x41, 0xFF, (byte)TypeId.Union, 0x00, 0xFD];
        Assert.Throws<InvalidDataException>(() => fory.Deserialize<object?>(unboundUnionBytes));
    }
}
