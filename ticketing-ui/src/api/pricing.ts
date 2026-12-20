import type { AxiosResponse } from 'axios';
import api from './client';
import type { PriceRule, TicketPrice, ApiResponse } from '../types';

export const pricingApi = {
  getRule: (eventId: string) =>
    api.get<ApiResponse<PriceRule>>(`/api/pricing/rules/${eventId}`).then((r: AxiosResponse<ApiResponse<PriceRule>>) => r.data.data),

  createRule: (body: { eventId: string; maxSurge: number; surgeMultiplier?: number }) =>
    api.post<ApiResponse<PriceRule>>('/api/pricing/rules', body).then((r: AxiosResponse<ApiResponse<PriceRule>>) => r.data.data),

  updateRule: (eventId: string, body: Partial<{ maxSurge: number; surgeMultiplier: number }>) =>
    api.put<ApiResponse<PriceRule>>(`/api/pricing/rules/${eventId}`, body).then((r: AxiosResponse<ApiResponse<PriceRule>>) => r.data.data),

  // Not wrapped in ApiResponse: pricing-service answers with the price itself.
  getTicketPrice: (ticketId: string) =>
    api.get<TicketPrice>(`/api/pricing/tickets/${ticketId}/price`).then((r: AxiosResponse<TicketPrice>) => r.data),
};
