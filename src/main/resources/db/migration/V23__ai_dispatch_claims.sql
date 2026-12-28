-- AI workers may dispatch each verified, funded V22 hold only once, even after a restart.
-- No customer, question, token value or prompt is stored here.
CREATE TABLE IF NOT EXISTS ai_dispatch_claims (
    reservation_id  CHAR(36) NOT NULL,
    PRIMARY KEY (reservation_id),
    CONSTRAINT fk_ai_dispatch_reservation FOREIGN KEY (reservation_id)
        REFERENCES ai_budget_reservations (reservation_id)
);
