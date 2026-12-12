package com.indocrm.indocrm.service;

import com.indocrm.indocrm.repository.TelecallerRepository;
import org.springframework.stereotype.Service;

@Service
public class CompanionAgentIdentity {
    private final TelecallerRepository telecallers;
    public CompanionAgentIdentity(TelecallerRepository telecallers) { this.telecallers = telecallers; }

    public String resolve(String supplied) {
        String name = supplied == null ? "" : supplied.trim();
        if (name.isEmpty()) throw new IllegalArgumentException("Set your actual CRM login username in Windows Companion.");
        var matches = telecallers.findAllByUsernameIgnoreCase(name);
        if (matches.size() != 1) throw new IllegalArgumentException(
            matches.isEmpty() ? "No telecaller account matches the Companion username: " + name :
            "Ambiguous telecaller usernames. Ask the administrator to resolve duplicate accounts.");
        var account = matches.get(0);
        if (!account.isEnabled()) throw new IllegalArgumentException("Telecaller account is disabled.");
        return account.getUsername();
    }
}
