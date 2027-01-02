/*
 *   Copyright 2027 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.web.embed;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.saiku.olap.dto.SimpleCubeElement;
import org.saiku.service.olap.ai.AiFilterSelection;

/** What a member list may show when the token restricts the hierarchy of that list. */
public final class ForcedMembers {

    private ForcedMembers() {}

    /** True if the filter names the members that are allowed; another operator cannot be applied here. */
    public static boolean isMemberList(AiFilterSelection forced) {
        String op = forced.getOp();
        return (op == null || op.isBlank() || "in".equalsIgnoreCase(op))
                && forced.getMembers() != null
                && !forced.getMembers().isEmpty();
    }

    /**
     * The members of {@code found} that are an allowed member, or above or below one.
     *
     * @param forced the token's filters on this hierarchy; a member has to pass each of them
     * @param sameLevel whether the list shows the level that the filter is on. If so, an allowed member
     *     that the search did not return (a large level) is added from the filter itself.
     */
    public static List<SimpleCubeElement> visible(
            List<SimpleCubeElement> found, List<AiFilterSelection> forced, boolean sameLevel, String q, int limit) {
        Map<String, SimpleCubeElement> out = new LinkedHashMap<>();
        for (SimpleCubeElement e : found) {
            if (e != null && forced.stream().allMatch(f -> isAllowed(e.getUniqueName(), f))) {
                out.put(e.getUniqueName(), e);
            }
        }
        if (sameLevel) {
            for (String member : forced.get(0).getMembers()) {
                if (member != null
                        && !out.containsKey(member)
                        && forced.stream().allMatch(f -> isAllowed(member, f))) {
                    String name = lastSegment(member);
                    if (q == null || q.isBlank() || lower(name).contains(lower(q.trim()))) {
                        out.put(member, new SimpleCubeElement(name, member, name));
                    }
                }
            }
        }
        List<SimpleCubeElement> all = new ArrayList<>(out.values());
        return all.size() > limit ? all.subList(0, limit) : all;
    }

    private static boolean isAllowed(String member, AiFilterSelection forced) {
        for (String allowed : forced.getMembers()) {
            if (member != null
                    && allowed != null
                    && (member.equals(allowed)
                            || member.startsWith(allowed + ".[")
                            || allowed.startsWith(member + ".["))) {
                return true;
            }
        }
        return false;
    }

    private static String lastSegment(String uniqueName) {
        int start = uniqueName.lastIndexOf(".[");
        String s = start < 0 ? uniqueName : uniqueName.substring(start + 1);
        return s.startsWith("[") && s.endsWith("]")
                ? s.substring(1, s.length() - 1).replace("]]", "]")
                : s;
    }

    private static String lower(String s) {
        return s.toLowerCase(Locale.ROOT);
    }
}
