/*
 * SPDX-FileCopyrightText: 2024-2026 Medulla / Natsu, http://www.medulla-tech.io
 * SPDX-License-Identifier: GPL-3.0-or-later
*/

package com.hmdm.plugins.netfilter.guice.module;

import com.hmdm.plugin.guice.module.PluginPersistenceModule;

import jakarta.servlet.ServletContext;

public class NetFilterPersistenceModule extends PluginPersistenceModule {

    public NetFilterPersistenceModule(ServletContext context) {
        super(context);
    }

    @Override
    protected String getMapperPackageName() {
        return "com.hmdm.plugins.netfilter.persistence.mapper";
    }

    @Override
    protected String getDomainObjectsPackageName() {
        return "com.hmdm.plugins.netfilter.persistence.domain";
    }
}
