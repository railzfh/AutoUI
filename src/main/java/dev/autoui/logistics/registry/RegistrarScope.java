package dev.autoui.logistics.registry;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

public final class RegistrarScope {
    public record Array(int id, String name, int node, ResourceLocation block) {}

    private final boolean global;
    private final Set<String> tags = new LinkedHashSet<>();
    private final Map<Integer, Array> arrays = new LinkedHashMap<>();
    private int color, nextArray;

    RegistrarScope(boolean global) {
        this.global = global;
        color = global ? 0xFFFFFF : 0x54C4B4;
    }

    public int color() { return color; }
    public Set<String> tags() { return Collections.unmodifiableSet(tags); }
    public Collection<Array> arrays() { return Collections.unmodifiableCollection(arrays.values()); }
    public Array array(int id) { return arrays.get(id); }

    public Array atNode(int node) {
        if (node == -1) return null;
        for (var array : arrays.values()) if (array.node() == node) return array;
        return null;
    }

    public void color(int rgb) {
        if (global || rgb < 0 || rgb > 0xFFFFFF) throw new IllegalArgumentException("Invalid scope color");
        color = rgb;
    }

    public void createTag(String tag) {
        if (!RegistrarRegistry.validName(tag) || !tags.contains(tag) && tags.size() >= RegistrarRegistry.MAX_TAGS) {
            throw new IllegalArgumentException("Invalid tag");
        }
        tags.add(tag);
    }

    boolean deleteTag(String tag) { return tags.remove(tag); }

    public Array createArray(String name) {
        if (global || !RegistrarRegistry.validName(name) || arrays.size() >= RegistrarRegistry.MAX_ARRAYS
                || nextArray == Integer.MAX_VALUE || arrays.values().stream().anyMatch(array -> array.name().equals(name))) {
            throw new IllegalArgumentException("Invalid array");
        }
        var array = new Array(nextArray++, name, -1, null);
        arrays.put(array.id(), array);
        return array;
    }

    public void bindArray(int id, int node, ResourceLocation block) {
        var array = arrays.get(id);
        var occupied = atNode(node);
        if (array == null || node < -1 || node >= RegistrarRegistry.MAX_NODES
                || node != -1 && !RegistrarRegistry.validResource(block)
                || array.block() != null && !array.block().equals(block) || occupied != null && occupied.id() != id) {
            throw new IllegalArgumentException("Invalid array binding");
        }
        arrays.put(id, new Array(id, array.name(), node, block));
    }

    CompoundTag save() {
        var tag = new CompoundTag();
        tag.putInt("color", color);
        tag.put("tags", RegistrarRegistry.writeNames(tags));
        tag.putInt("nextArray", nextArray);
        var savedArrays = new ListTag();
        for (var array : arrays.values()) {
            var saved = new CompoundTag();
            saved.putInt("id", array.id());
            saved.putString("name", array.name());
            saved.putInt("node", array.node());
            if (array.block() != null) saved.putString("type", array.block().toString());
            savedArrays.add(saved);
        }
        tag.put("arrays", savedArrays);
        return tag;
    }

    void load(CompoundTag tag) {
        tags.addAll(RegistrarRegistry.readNames(tag, "tags"));
        if (global) return;
        if (tag.contains("color", Tag.TAG_INT)) {
            int savedColor = tag.getInt("color");
            if (savedColor >= 0 && savedColor <= 0xFFFFFF) color = savedColor;
        }
        nextArray = Math.max(0, tag.getInt("nextArray"));
        var saved = tag.getList("arrays", Tag.TAG_COMPOUND);
        for (int i = 0; i < Math.min(RegistrarRegistry.MAX_ARRAYS, saved.size()); i++) {
            var row = saved.getCompound(i);
            if (!row.contains("id", Tag.TAG_INT) || !row.contains("node", Tag.TAG_INT)) continue;
            int id = row.getInt("id"), node = row.getInt("node");
            var name = row.getString("name");
            var block = ResourceLocation.tryParse(row.getString("type"));
            if (id < 0 || id == Integer.MAX_VALUE || !RegistrarRegistry.validName(name)
                    || arrays.containsKey(id) || arrays.values().stream().anyMatch(array -> array.name().equals(name))) continue;
            if (!RegistrarRegistry.validResource(block)) block = null;
            if (node < 0 || node >= RegistrarRegistry.MAX_NODES || block == null || atNode(node) != null) node = -1;
            arrays.put(id, new Array(id, name, node, block));
            nextArray = Math.max(nextArray, id + 1);
        }
    }
}
