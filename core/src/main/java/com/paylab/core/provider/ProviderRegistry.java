package com.paylab.core.provider;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
public class ProviderRegistry {
    private final Map<String, ProviderAdapter> byProfile = new HashMap<>();
    private final List<ProviderAdapter> all;
    public ProviderRegistry(List<ProviderAdapter> adapters) {
        all = adapters;
        for (ProviderAdapter a : adapters) {
            if (byProfile.put(a.profile(), a) != null) throw new IllegalStateException("perfil duplicado: " + a.profile());
        }
        if (!byProfile.containsKey("generic")) throw new IllegalStateException("falta el perfil generic");
    }
    public ProviderAdapter of(String profile) { return byProfile.getOrDefault(profile, byProfile.get("generic")); }
    public List<ProviderAdapter> all() { return all; }
}
