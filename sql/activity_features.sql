SELECT customer_id, CAST(? AS VARCHAR) AS snapshot_time, min(recency_days) AS recency_days,
       CASE WHEN complete_days >= 7 THEN count(*) FILTER (WHERE first_window <= 7) END AS order_count_7d,
       CASE WHEN complete_days >= 7 THEN coalesce(sum(amount) FILTER (WHERE first_window <= 7), 0) END AS sales_amount_7d,
       CASE WHEN complete_days >= 30 THEN count(*) FILTER (WHERE first_window <= 30) END AS order_count_30d,
       CASE WHEN complete_days >= 30 THEN coalesce(sum(amount) FILTER (WHERE first_window <= 30), 0) END AS sales_amount_30d,
       CASE WHEN complete_days >= 90 THEN count(*) FILTER (WHERE first_window <= 90) END AS order_count_90d,
       CASE WHEN complete_days >= 90 THEN coalesce(sum(amount) FILTER (WHERE first_window <= 90), 0) END AS sales_amount_90d,
       CASE WHEN complete_days >= 180 THEN count(*) END AS order_count_180d,
       CASE WHEN complete_days >= 180 THEN sum(amount) END AS sales_amount_180d
FROM purchases CROSS JOIN coverage
GROUP BY customer_id, complete_days
ORDER BY customer_id;
