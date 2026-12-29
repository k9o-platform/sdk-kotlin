# Consumer R8 rules for the k9o Gate SDK.
# Only what is reached by reflection is kept. Everything else, the token signature checks included, may be shrunk,
# inlined and renamed.

# Gson reads and writes the classes below by reflection, taking field names from the class where there is no
# @SerializedName, and element types from generic signatures. Gson ships no rules of its own.
-keepattributes Signature,RuntimeVisibleAnnotations,AnnotationDefault
-keep,allowobfuscation,allowshrinking class com.google.gson.reflect.TypeToken
-keep,allowobfuscation,allowshrinking class * extends com.google.gson.reflect.TypeToken

# Sessions, users and the response envelope.
-keep class dev.k9o.gate.Envelope { <fields>; }
-keep class dev.k9o.gate.EndUser { <fields>; }
-keep class dev.k9o.gate.Session { <fields>; }
-keep class dev.k9o.gate.AuthResult { <fields>; }
-keep class dev.k9o.gate.RefreshResult { <fields>; }
-keep class dev.k9o.gate.SignInBody { <fields>; }
-keep class dev.k9o.gate.RefreshTokenBody { <fields>; }
-keep class dev.k9o.gate.SignOutBody { <fields>; }
-keep class dev.k9o.gate.SignOutResponse { <fields>; }
-keep class dev.k9o.gate.RevokeAllResponse { <fields>; }
-keep class dev.k9o.gate.LocateBody { <fields>; }
-keep class dev.k9o.gate.LocateAnswer { <fields>; }

# Sign-up, email verification, one-time codes.
-keep class dev.k9o.gate.SignUpBody { <fields>; }
-keep class dev.k9o.gate.SignUpWire { <fields>; }
-keep class dev.k9o.gate.SignUpResult { <fields>; }
-keep class dev.k9o.gate.VerifyEmailBody { <fields>; }
-keep class dev.k9o.gate.VerifyEmailWire { <fields>; }
-keep class dev.k9o.gate.VerifyEmailResult { <fields>; }
-keep class dev.k9o.gate.RequestOtpBody { <fields>; }
-keep class dev.k9o.gate.RequestOtpResult { <fields>; }
-keep class dev.k9o.gate.OtpIssued { <fields>; }
-keep class dev.k9o.gate.VerifyOtpBody { <fields>; }
-keep class dev.k9o.gate.VerifyOtpResult { <fields>; }

# Magic links. MlWire is what KeystoreNativeMagicLinkStore writes to disk, so its names must not change between builds.
-keep class dev.k9o.gate.MlWire { <fields>; }
-keep class dev.k9o.gate.SendMagicLinkBody { <fields>; }
-keep class dev.k9o.gate.RedeemMagicLinkBody { <fields>; }
-keep class dev.k9o.gate.MagicLinkSent { <fields>; }
-keep class dev.k9o.gate.RequestMagicLinkResult { <fields>; }
-keep class dev.k9o.gate.CompleteNativeMagicLinkResult$Redeemed { <fields>; }

# Passkeys and second factors.
-keep class dev.k9o.gate.EmptyBody { <fields>; }
-keep class dev.k9o.gate.BeginPasskeySignInBody { <fields>; }
-keep class dev.k9o.gate.Passkey { <fields>; }
-keep class dev.k9o.gate.FinishPasskeyRegistrationResult { <fields>; }
-keep class dev.k9o.gate.FinishPasskeySignInResult { <fields>; }
-keep class dev.k9o.gate.TotpEnrollBody { <fields>; }
-keep class dev.k9o.gate.TotpEnrollment { <fields>; }
-keep class dev.k9o.gate.EnrollTotpResult { <fields>; }
-keep class dev.k9o.gate.TotpConfirmBody { <fields>; }
-keep class dev.k9o.gate.TotpFactor { <fields>; }
-keep class dev.k9o.gate.ConfirmTotpResult { <fields>; }
-keep class dev.k9o.gate.MfaMethod { <fields>; }
-keep class dev.k9o.gate.ListMfaMethodsResult { <fields>; }
-keep class dev.k9o.gate.MfaMethodRenameBody { <fields>; }
-keep class dev.k9o.gate.DeleteMfaMethodResult { <fields>; }
-keep class dev.k9o.gate.MfaChallengeBody { <fields>; }
-keep class dev.k9o.gate.MfaResident { <fields>; }
-keep class dev.k9o.gate.MfaChallenge { <fields>; }
-keep class dev.k9o.gate.MfaChallengeResult { <fields>; }

# Password reset, invitations, session checks.
-keep class dev.k9o.gate.PasswordResetRequestBody { <fields>; }
-keep class dev.k9o.gate.PasswordResetRequested { <fields>; }
-keep class dev.k9o.gate.RequestPasswordResetResult { <fields>; }
-keep class dev.k9o.gate.PasswordResetRedeemBody { <fields>; }
-keep class dev.k9o.gate.RedeemPasswordResetResult { <fields>; }
-keep class dev.k9o.gate.InvitationRedeemBody { <fields>; }
-keep class dev.k9o.gate.InvitedUser { <fields>; }
-keep class dev.k9o.gate.RedeemInvitationResult { <fields>; }
-keep class dev.k9o.gate.VerifySessionBody { <fields>; }
-keep class dev.k9o.gate.VerifiedClaims { <fields>; }
-keep class dev.k9o.gate.VerifySessionResult { <fields>; }

# Push devices.
-keep class dev.k9o.gate.RegisterDeviceInput { <fields>; }
-keep class dev.k9o.gate.RefreshDeviceInput { <fields>; }
-keep class dev.k9o.gate.Device { <fields>; }
-keep class dev.k9o.gate.RemoveDeviceResult { <fields>; }

# The crypto library behind KeystoreTokenStore refers to annotations that are not on an app's classpath. Without this,
# R8 stops the build of an app that uses the store.
-dontwarn com.google.errorprone.annotations.**
