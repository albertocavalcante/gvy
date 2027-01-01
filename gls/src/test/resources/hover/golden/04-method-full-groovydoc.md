<!-- profile: STANDARD_MARKDOWN -->
com.example.billing.InvoiceService

```groovy
Invoice createInvoice(
    String customerId,
    BigDecimal amount,
    Currency currency = USD
)
```

> **Deprecated**: Use `createInvoice(InvoiceRequest)` instead.

---

Creates a new invoice for the given customer using `BigDecimal`.

**Parameters**
- `customerId` — unique customer identifier
- `amount` — positive invoice total
- `currency` — ISO currency code

**Returns**
the persisted `Invoice` record

**Throws**
- `IllegalArgumentException` — if `amount` is not positive

**See Also**
- `createInvoice(InvoiceRequest)`

*Since 1.0 · Author: Ada Lovelace*

<!-- profile: VSCODE_RICH -->
<span style="color:var(--vscode-descriptionForeground);">com.example.billing.InvoiceService</span>

```groovy
Invoice createInvoice(
    String customerId,
    BigDecimal amount,
    Currency currency = USD
)
```

> **<span style="color:var(--vscode-editorWarning-foreground);">Deprecated</span>**: Use `createInvoice(InvoiceRequest)` instead.

---

Creates a new invoice for the given customer using `BigDecimal`.

**Parameters**
- `customerId` — unique customer identifier
- `amount` — positive invoice total
- `currency` — ISO currency code

**Returns**
the persisted `Invoice` record

**Throws**
- `IllegalArgumentException` — if `amount` is not positive

**See Also**
- `createInvoice(InvoiceRequest)`

*Since 1.0 · Author: Ada Lovelace*

<!-- profile: PLAIN_TEXT -->
com.example.billing.InvoiceService

Invoice createInvoice(
    String customerId,
    BigDecimal amount,
    Currency currency = USD
)

Deprecated: Use createInvoice(InvoiceRequest) instead.

Creates a new invoice for the given customer using BigDecimal.

Parameters:
- customerId - unique customer identifier
- amount - positive invoice total
- currency - ISO currency code

Returns:
the persisted Invoice record

Throws:
- IllegalArgumentException - if amount is not positive

See Also:
- createInvoice(InvoiceRequest)

Since 1.0 · Author: Ada Lovelace
