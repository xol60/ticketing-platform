import { useEffect, useRef, useState } from 'react';
import type { Order } from '../types';

type StreamEvent = { type: string; data: Partial<Order> };

export function useOrderStream(orderId: string | null, onUpdate: (event: StreamEvent) => void) {
  const esRef = useRef<EventSource | null>(null);
  const [connected, setConnected] = useState(false);

  useEffect(() => {
    if (!orderId) return;

    // No token in the URL: it would land in nginx's access log. EventSource
    // sends the access_token cookie by itself on the same origin. If that
    // cookie has expired, the stream gets a 401 and onerror closes it; the
    // page's next API call refreshes the session.
    const es = new EventSource(`/api/orders/${orderId}/stream`);
    esRef.current = es;

    es.onopen = () => setConnected(true);
    es.onmessage = (e) => {
      try { onUpdate(JSON.parse(e.data)); } catch { /* ignore */ }
    };
    es.onerror = () => { setConnected(false); es.close(); };

    return () => { es.close(); setConnected(false); };
  }, [orderId]); // eslint-disable-line react-hooks/exhaustive-deps

  return { connected };
}
