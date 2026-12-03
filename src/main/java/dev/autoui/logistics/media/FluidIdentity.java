package dev.autoui.logistics.media;

import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.neoforged.neoforge.fluids.FluidStack;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Stable fingerprints identify the original component patch, independent of fluid quantity. */
public final class FluidIdentity {
    private static final String EMPTY_COMPONENT_HASH = hash(new CompoundTag());

    private FluidIdentity() {}

    public static String id(FluidStack stack) {
        return BuiltInRegistries.FLUID.getKey(stack.getFluid()).toString();
    }

    public static String componentHash(FluidStack stack, HolderLookup.Provider registries) {
        return componentHash(stack.getComponentsPatch(), registries);
    }

    public static String componentHash(DataComponentPatch patch, HolderLookup.Provider registries) {
        if (patch.isEmpty()) return EMPTY_COMPONENT_HASH;
        if (patch.entrySet().stream().anyMatch(entry -> entry.getKey().isTransient())) {
            throw new IllegalArgumentException("Fluid has components that cannot be saved");
        }
        var tag = DataComponentPatch.CODEC.encodeStart(registries.createSerializationContext(NbtOps.INSTANCE), patch)
                .getOrThrow(IllegalArgumentException::new);
        return hash(tag);
    }

    private static String hash(Tag tag) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            try (var output = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest))) {
                writeCanonical(tag, output);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException encodingFailed) {
            throw new IllegalArgumentException("Fluid components could not be encoded", encodingFailed);
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static void writeCanonical(Tag tag, DataOutputStream output) throws IOException {
        output.writeByte(tag.getId());
        if (tag instanceof CompoundTag compound) {
            var keys = compound.getAllKeys().stream().sorted().toList();
            output.writeInt(keys.size());
            for (var key : keys) {
                output.writeUTF(key);
                writeCanonical(compound.get(key), output);
            }
        } else if (tag instanceof ListTag list) {
            output.writeInt(list.size());
            for (var entry : list) writeCanonical(entry, output);
        } else tag.write(output);
    }
}
