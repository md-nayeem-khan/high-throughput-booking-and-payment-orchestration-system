-- What the user may see of the card that paid: its brand and last four digits (PCI-DSS 3.4.1), from
-- the provider's answer. Never the card number itself: the database refuses anything but 4 digits.
ALTER TABLE payments
    ADD COLUMN card_brand VARCHAR(20),
    ADD COLUMN card_last4 VARCHAR(4),
    ADD CONSTRAINT chk_payment_card_last4 CHECK (card_last4 ~ '^[0-9]{4}$'),
    ADD CONSTRAINT chk_payment_card_brand CHECK (card_brand ~ '^[a-z_]{1,20}$');
