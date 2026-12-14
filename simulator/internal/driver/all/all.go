// Package all enlaza todos los drivers de perfil (import en blanco: cada uno se registra en init()).
package all

import (
	_ "paylab/simulator/internal/driver/generic"
	_ "paylab/simulator/internal/driver/mercadopago"
	_ "paylab/simulator/internal/driver/paypal"
	_ "paylab/simulator/internal/driver/payu"
	_ "paylab/simulator/internal/driver/placetopay"
	_ "paylab/simulator/internal/driver/stripe"
	_ "paylab/simulator/internal/driver/transbank"
	_ "paylab/simulator/internal/driver/wompi"
)
