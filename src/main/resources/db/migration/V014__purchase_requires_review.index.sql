DROP INDEX purchases_report_id_buyer_id_idx;

CREATE UNIQUE INDEX purchases_report_id_buyer_id_idx ON purchases(report_id, buyer_id) WHERE status IN ('pending', 'paid', 'requires_review');