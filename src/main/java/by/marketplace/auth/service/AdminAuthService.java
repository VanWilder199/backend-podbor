package by.marketplace.auth.service;

import by.marketplace.auth.dto.*;

import java.util.UUID;

public interface AdminAuthService {

    AdminAuthResponse login(AdminLoginRequest req, String ip);
    AdminTotpSetupResponse setupTotp(AdminSetupTotpRequest req, String ip);
    AdminDto getCurrentAdmin(UUID adminId);
}
