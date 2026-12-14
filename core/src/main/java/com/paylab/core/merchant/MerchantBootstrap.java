package com.paylab.core.merchant;

import com.paylab.core.provider.MerchantProvisioner;
import com.paylab.core.provider.ProviderRegistry;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/** Cada perfil crea sus comercios de laboratorio desde el entorno. */
@Component
public class MerchantBootstrap implements ApplicationRunner {
    private final ProviderRegistry registry; private final MerchantProvisioner provisioner;
    public MerchantBootstrap(ProviderRegistry r, MerchantProvisioner p) { registry = r; provisioner = p; }
    @Override public void run(ApplicationArguments args) { registry.all().forEach(a -> a.provision(provisioner)); }
}
