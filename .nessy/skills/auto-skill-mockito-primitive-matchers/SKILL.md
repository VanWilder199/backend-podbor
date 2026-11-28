---
name: auto-skill-mockito-primitive-matchers
description: Mockito any() returns null — use anyLong(), anyInt() for primitives to avoid NPE on auto-unboxing
source: auto-skill
extracted_at: '2026-09-21T14:52:33.229Z'
---

## Problem: Mockito `any()` + primitive parameter → NPE

`Mockito.any()` returns `null` for reference types. When used as an argument matcher for a **primitive** parameter (e.g. `long`), Java auto-unboxes `null` → `NullPointerException`.

### Symptom

```
java.lang.NullPointerException: Cannot invoke "java.lang.Long.longValue()"
because the return value of "org.mockito.Mockito.any()" is null
```

### Example

```java
// Service method:
BePaidCheckoutResponse createCheckout(UUID purchaseId, long amountByn, String description);

// ❌ WRONG — any() returns null, auto-unbox of null for `long` → NPE
Mockito.when(bePaidClient.createCheckout(Mockito.any(), Mockito.any(), Mockito.any()))
    .thenReturn(new BePaidCheckoutResponse(new BePaidCheckoutResponse.Checkout("fake-token")));

// ✅ CORRECT — use primitive-specific matchers
Mockito.when(bePaidClient.createCheckout(Mockito.any(), Mockito.anyLong(), Mockito.any()))
    .thenReturn(new BePaidCheckoutResponse(new BePaidCheckoutResponse.Checkout("fake-token")));
```

### Rule

| Primitive type | Wrong | Correct |
|---|---|---|
| `long` | `any()` | `anyLong()` |
| `int` | `any()` | `anyInt()` |
| `boolean` | `any()` | `anyBoolean()` |
| `double` | `any()` | `anyDouble()` |
| `float` | `any()` | `anyFloat()` |
| `short` | `any()` | `anyShort()` |
| `byte` | `any()` | `anyByte()` |
| `char` | `any()` | `anyChar()` |

### Important: all-or-nothing rule

If you use **any** matcher (`any()`, `anyLong()`, etc.) for **any** argument, **all** arguments must use matchers. You cannot mix matchers with concrete values:

```java
// ❌ WRONG — mixing matcher with concrete value
Mockito.when(service.doSomething(Mockito.any(), 100L, Mockito.any()))
    .thenReturn(response);

// ✅ CORRECT — all matchers
Mockito.when(service.doSomething(Mockito.any(), Mockito.anyLong(), Mockito.any()))
    .thenReturn(response);

// ✅ ALTERNATIVE — all concrete values (no matchers at all)
Mockito.when(service.doSomething(someUuid, 100L, "desc"))
    .thenReturn(response);
```
